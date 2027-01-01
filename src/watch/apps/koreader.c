/* SPDX-License-Identifier: Apache-2.0 */
/* apps/koreader.c: BLE page turner for KOReader via an Android companion app (docs/ble.md).
 *
 * Sends short ASCII commands over Samsung's service 7 with a reserved seq_id (no notification needed; Galaxy Wearable ignores it and the Android app listens read-only on BLE notify):
 *   "KR:NEXT"  tap the main card
 *   "KR:PREV"  hold the main card for 2 s, or tap the "Prev" pill
 * "Wake" toggles keeping the screen on while reading (restored when the app closes). Only that 1-byte preference is saved in /user/koreader.sav (never on page turns). */
#include "ui.h"
#include "icons.h"

#define KR_PATH "/user/koreader.sav"
#define KR_MAGIC 0x31524f4bu                                     /* "KOR1" */
#define KR_SEQ_ID 0xFFFFFFFCu                                    /* reserved seq_id (distinct from 0xFFFFFFFE / 0xFFFFFFFD in docs/ble.md) */
#define KR_HOLD_MS 2000u
#define KR_STATUS_MS 1200u
#define KR_SAVE_MS 3000u
#define KR_BAR_W 214

#define KR_EV_PRESS_LOST 3u                                      /* LV_EVENT_PRESS_LOST (LVGL 8.3) */
#define KR_EV_RELEASED 8u                                        /* LV_EVENT_RELEASED (LVGL 8.3) */
#define KR_CARD_DOWN 0x3186                                      /* slightly brighter than C_CARD while pressed */

#define kr_phone_linked()            F(0x2c0e6ef4, u32, (void))()
#define kr_send_reply(seq, text, n)  F(0x2c112f58, u32, (u32, const char *, u32))(seq, text, n)
#define kr_keepalive()               F(0x2c224f2c, void, (void))()
#define kr_set_screen_off_off(v)     F(0x2c224d60, void, (u32))(v)

typedef struct { u32 magic; u8 keep_on, pad[3]; } KrFile;
typedef struct {
    u32 press_t, status_t, dirty_t, sent;
    u8 pressing, lp_fired, keep_on, dirty, link_ok, status_active, tick_div, pad;
    lv_obj_t *card, *l_action, *l_info, *l_link, *bar, *b_prev, *b_wake, *l_wake;
    lv_timer_t *timer;
    char t_action[TXT_MAX], t_info[TXT_MAX], t_link[TXT_MAX], t_wake[TXT_MAX];
} Kr;

static void kr_save(Kr *s) { KrFile f; fill8(&f, 0, sizeof f); f.magic = KR_MAGIC; f.keep_on = s->keep_on; blob_save(KR_PATH, &f, sizeof f); }
static void kr_flush(Kr *s) { if (s->dirty) { s->dirty = 0; kr_save(s); } }

static void kr_render_wake(Kr *s) {
    set_txt(s->l_wake, s->t_wake, "Wake");
    set_bg_color(s->b_wake, s->keep_on ? C_BTN : C_BTN_OFF);
}

static void kr_render_info(Kr *s) {
    char b[TXT_MAX], *p = put(b, "Sent: ");
    putn(p, s->sent, 1);
    set_txt(s->l_info, s->t_info, b);
}

static void kr_render_link(Kr *s) {
    set_txt(s->l_link, s->t_link, s->link_ok ? "BLE linked" : "No phone");
    set_text_color(s->l_link, s->link_ok ? C_A : C_WARN);
}

static void kr_hide_bar(Kr *s) {
    lv_obj_add_flag(s->bar, FL_HIDDEN);
    lv_obj_set_width(s->bar, 0);
    set_bg_color(s->card, C_CARD);
}

static void kr_set_status(Kr *s, const char *msg, u16 color) {
    set_txt(s->l_action, s->t_action, msg);
    set_text_color(s->l_action, color);
    s->status_active = 1;
    s->status_t = lv_tick_get();
}

static void kr_send_cmd(Kr *s, const char *cmd, u32 len, const char *label, u32 motor_id) {
    s->link_ok = kr_phone_linked() ? 1 : 0;
    kr_render_link(s);
    if (!s->link_ok) {
        kr_set_status(s, "NO LINK", C_WARN);
        motor_once(4, 1);
        return;
    }
    kr_send_reply(KR_SEQ_ID, cmd, len);
    s->sent++;
    kr_render_info(s);
    kr_set_status(s, label, C_WHITE);
    motor_once(motor_id, 1);
}

static void kr_card_event(lv_event_t *e) {
    Kr *s = (Kr *)lv_event_get_user_data(e);
    u32 code = lv_event_get_code(e);
    if (code == EV_PRESSED) {
        s->pressing = 1;
        s->lp_fired = 0;
        s->press_t = lv_tick_get();
        set_bg_color(s->card, KR_CARD_DOWN);
    } else if (code == KR_EV_PRESS_LOST || code == KR_EV_RELEASED) {
        s->pressing = 0;
        kr_hide_bar(s);
    } else if (code == EV_CLICKED) {
        s->pressing = 0;
        kr_hide_bar(s);
        if (s->lp_fired) { s->lp_fired = 0; return; }            /* release after 2 s hold must not also trigger NEXT */
        kr_send_cmd(s, "KR:NEXT", 7, "NEXT", 1);
    }
}

static void kr_btn_event(lv_event_t *e) {
    Kr *s = (Kr *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;
    if (t == s->b_prev) {
        kr_send_cmd(s, "KR:PREV", 7, "PREV", 4);
    } else if (t == s->b_wake) {
        s->keep_on = (u8)(!s->keep_on);
        kr_set_screen_off_off(s->keep_on);
        if (s->keep_on) kr_keepalive();
        s->dirty = 1;
        s->dirty_t = lv_tick_get();
        kr_render_wake(s);
        kr_set_status(s, s->keep_on ? "WAKE ON" : "SLEEP", s->keep_on ? C_A : C_MUTED);
        motor_once(1, 1);
    }
}

static void kr_tick(lv_timer_t *t) {
    Kr *s = (Kr *)timer_user_data(t);
    u32 now = lv_tick_get();
    if (s->pressing && !s->lp_fired) {
        u32 elapsed = now - s->press_t;
        if (elapsed >= KR_HOLD_MS) {
            s->pressing = 0;
            s->lp_fired = 1;
            kr_hide_bar(s);
            kr_send_cmd(s, "KR:PREV", 7, "PREV", 4);
        } else {
            i32 w = (i32)((elapsed * KR_BAR_W) / KR_HOLD_MS);
            lv_obj_clear_flag(s->bar, FL_HIDDEN);
            lv_obj_set_width(s->bar, w > 4 ? w : 4);
        }
    }
    if (s->status_active && now - s->status_t >= KR_STATUS_MS) {
        s->status_active = 0;
        set_txt(s->l_action, s->t_action, "READY");
        set_text_color(s->l_action, C_WHITE);
    }
    if (s->dirty && now - s->dirty_t >= KR_SAVE_MS) kr_flush(s);
    if (++s->tick_div >= 10) {
        s->tick_div = 0;
        u8 linked = kr_phone_linked() ? 1 : 0;
        if (linked != s->link_ok) { s->link_ok = linked; kr_render_link(s); }
        if (s->keep_on) kr_keepalive();
    }
}

static lv_obj_t *kr_card_text(lv_obj_t *parent, i32 y, const void *font, u16 color, const char *text) {
    lv_obj_t *l = mk_text(parent, 0, y, 254, font, color, ALIGN_CENTER, text);
    lv_obj_clear_flag(l, FL_CLICKABLE);
    return l;
}

static void *koreader_create(lv_obj_t *root) {
    Kr *s = (Kr *)app_malloc(sizeof(Kr)); if (!s) return 0;
    fill8(s, 0, sizeof(Kr));
    KrFile f;
    if (blob_load(KR_PATH, &f, sizeof f) && f.magic == KR_MAGIC) s->keep_on = f.keep_on ? 1 : 0;
    if (s->keep_on) { kr_set_screen_off_off(1); kr_keepalive(); }
    s->link_ok = kr_phone_linked() ? 1 : 0;

    mk_text(root, 0, 8, SCREEN_W, FT_SMALL, C_MUTED, ALIGN_CENTER, "KOReader");

    s->card = mk_box(root, 1, 42, 254, 286, 26, C_CARD);
    lv_obj_add_event_cb(s->card, kr_card_event, 0, s);
    kr_card_text(s->card, 22, FT_SMALL, C_MUTED, "Tap: Next");
    s->l_action = kr_card_text(s->card, 82, FT_POINT, C_WHITE, "READY");
    s->l_info = kr_card_text(s->card, 148, FT_SMALL, C_MUTED, "");
    s->l_link = kr_card_text(s->card, 182, FT_SMALL, C_MUTED, "");
    kr_card_text(s->card, 220, FT_SMALL, C_MUTED, "Hold 2s: Prev");
    s->bar = mk_box(s->card, 20, 256, 0, 8, 4, C_BTN);
    lv_obj_clear_flag(s->bar, FL_CLICKABLE);
    lv_obj_add_flag(s->bar, FL_HIDDEN);

    s->b_prev = mk_pill(root, 6, 342, 118, "Prev", 0, kr_btn_event, s);
    s->b_wake = mk_pill(root, 132, 342, 118, "", &s->l_wake, kr_btn_event, s);

    kr_render_info(s);
    kr_render_link(s);
    kr_render_wake(s);
    s->timer = lv_timer_create(kr_tick, 100, s);
    return s;
}

static int koreader_back(void *st) {
    Kr *s = (Kr *)st;
    s->pressing = 0;
    return 0;
}

static void koreader_destroy(void *st) {
    Kr *s = (Kr *)st;
    if (s->timer) { lv_timer_del(s->timer); s->timer = 0; }
    if (s->keep_on) kr_set_screen_off_off(0);                    /* always restore screen-off when leaving */
    kr_flush(s);
    app_free(s);
}

APP_EXPORT(koreader, "KOReader", &ICON_KOREADER, koreader_create, koreader_back, koreader_destroy)
