/* SPDX-License-Identifier: Apache-2.0 */
/* apps/koreader.c: AMOLED-optimized BLE page turner & frontlight toggle for KOReader (docs/ble.md).
 *
 * Sends short ASCII commands over Samsung's service 7 with a reserved seq_id (no notification needed; Galaxy Wearable ignores it and the Android app listens read-only on BLE notify):
 *   "KR:NEXT"  tap the main area
 *   "KR:PREV"  hold the main area for 2 s, or swipe up/down
 *   "KR:FL"    tap "Light", or swipe left (ToggleFrontlight)
 * AMOLED power saving: pure black background (C_BLACK) on all cards/buttons, 1 px dark borders, dim text, pixel shifting against burn-in, optional "Eco" stealth mode (near-100% black),
 * adaptive timer period (100 ms while holding, 1000 ms when idle), optional vibration toggle ("Vib"), and auto-disable "Wake" after 10 minutes of inactivity.
 * Only the 3-byte preferences (keep_on, vibe, eco) are saved in /user/koreader.sav (never on page turns). */
#include "ui.h"
#include "icons.h"

#define KR_PATH "/user/koreader.sav"
#define KR_MAGIC 0x32524f4bu                                     /* "KOR2" */
#define KR_SEQ_ID 0xFFFFFFFCu                                    /* reserved seq_id (distinct from 0xFFFFFFFE / 0xFFFFFFFD in docs/ble.md) */
#define KR_HOLD_MS 2000u
#define KR_STATUS_MS 1200u
#define KR_FLASH_MS 300u
#define KR_SAVE_MS 3000u
#define KR_SHIFT_MS 60000u                                       /* nudge static text/dot every 60 s to prevent OLED burn-in */
#define KR_WAKE_TIMEOUT_MS 600000u                               /* turn Wake off after 10 minutes without interaction */
#define KR_TIMER_HOLD_MS 100u
#define KR_TIMER_BUSY_MS 250u
#define KR_TIMER_IDLE_MS 1000u
#define KR_BAR_W 214

#define KR_EV_PRESS_LOST 3u                                      /* LV_EVENT_PRESS_LOST (LVGL 8.3) */
#define KR_EV_RELEASED 8u                                        /* LV_EVENT_RELEASED (LVGL 8.3) */

/* Dim RGB565 palette for AMOLED power saving and night reading (all surfaces stay pure black 0x0000) */
#define KR_C_BORDER    0x18c3                                    /* subtle dark grey outline */
#define KR_C_ULTRA_DIM 0x2104                                    /* faint hint for exiting Eco mode */
#define KR_C_DIM       0x39e7                                    /* secondary dim text */
#define KR_C_TEXT      0x6b4d                                    /* muted main text (avoids full white) */
#define KR_C_ON        0x3c94                                    /* muted teal for active toggles / BLE ok */
#define KR_C_WARN      0x8000                                    /* dim red for disconnected / error */

#define kr_phone_linked()            F(0x2c0e6ef4, u32, (void))()
#define kr_send_reply(seq, text, n)  F(0x2c112f58, u32, (u32, const char *, u32))(seq, text, n)
#define kr_keepalive()               F(0x2c224f2c, void, (void))()
#define kr_set_screen_off_off(v)     F(0x2c224d60, void, (u32))(v)
#define kr_set_border_color(o, c)    F(0x2c27d584, void, (lv_obj_t *, u16, u32))(o, c, 0)
#define kr_timer_set_period(t, ms)   F(0x2c28a630, void, (lv_timer_t *, u32))(t, ms)
#define kr_timer_reset(t)            F(0x2c28a64a, void, (lv_timer_t *))(t)

typedef struct { u32 magic; u8 keep_on, vibe, eco, pad; } KrFile;
typedef struct {
    u32 press_t, status_t, dirty_t, shift_t, act_t, timer_ms, sent;
    u8 pressing, lp_fired, keep_on, vibe, eco, dirty, link_ok, status_active, shift_idx, pad[3];
    lv_obj_t *l_title, *card, *l_hint1, *l_action, *l_info, *l_link, *l_hint2, *bar, *dot;
    lv_obj_t *b_light, *l_light, *b_eco, *l_eco, *b_wake, *l_wake, *b_vib, *l_vib;
    lv_timer_t *timer;
    char t_action[TXT_MAX], t_info[TXT_MAX], t_link[TXT_MAX];
} Kr;

static const i32 KR_SHIFT_X[8] = { 0, 2, 3, 2, 0, -2, -3, -2 };
static const i32 KR_SHIFT_Y[8] = { 0, 2, 0, -2, -3, -2, 0, 2 };

static void kr_save(Kr *s) {
    KrFile f; fill8(&f, 0, sizeof f);
    f.magic = KR_MAGIC; f.keep_on = s->keep_on; f.vibe = s->vibe; f.eco = s->eco;
    blob_save(KR_PATH, &f, sizeof f);
}
static void kr_flush(Kr *s) { if (s->dirty) { s->dirty = 0; kr_save(s); } }
static void kr_mark_dirty(Kr *s) { s->dirty = 1; s->dirty_t = lv_tick_get(); }
static void kr_touch(Kr *s) { s->act_t = lv_tick_get(); }
static void kr_buzz(Kr *s, u32 id) { if (s->vibe) motor_once(id, 1); }

static void kr_sync_timer(Kr *s) {
    if (!s->timer) return;
    u32 want = s->pressing ? KR_TIMER_HOLD_MS : ((s->status_active || s->dirty) ? KR_TIMER_BUSY_MS : KR_TIMER_IDLE_MS);
    if (want != s->timer_ms) {
        s->timer_ms = want;
        kr_timer_set_period(s->timer, want);
        if (want == KR_TIMER_HOLD_MS) kr_timer_reset(s->timer);
    }
}

static void kr_apply_shift(Kr *s) {
    i32 dx = KR_SHIFT_X[s->shift_idx & 7];
    i32 dy = KR_SHIFT_Y[s->shift_idx & 7];
    lv_obj_set_pos(s->l_hint1, dx, 18 + dy);
    lv_obj_set_pos(s->l_action, dx, 68 + dy);
    lv_obj_set_pos(s->l_info, dx, 128 + dy);
    lv_obj_set_pos(s->l_link, dx, 160 + dy);
    lv_obj_set_pos(s->l_hint2, dx, 198 + dy);
    lv_obj_set_pos(s->dot, 124 + dx * 4, 24 + dy * 3);
}

static void kr_render_dot(Kr *s) {
    u16 c = s->status_active ? KR_C_TEXT : (s->link_ok ? KR_C_ON : KR_C_WARN);
    set_bg_color(s->dot, c);
}

static void kr_render_info(Kr *s) {
    char b[TXT_MAX], *p = put(b, "Sent: ");
    putn(p, s->sent, 1);
    set_txt(s->l_info, s->t_info, b);
}

static void kr_render_link(Kr *s) {
    set_txt(s->l_link, s->t_link, s->link_ok ? "BLE ok" : "No phone");
    set_text_color(s->l_link, s->link_ok ? KR_C_ON : KR_C_WARN);
    kr_render_dot(s);
}

static void kr_style_btn(lv_obj_t *b, lv_obj_t *l, u8 active, u8 eco) {
    if (eco) {
        set_border_width(b, 0);
        return;
    }
    set_border_width(b, 1);
    kr_set_border_color(b, active ? KR_C_ON : KR_C_BORDER);
    set_text_color(l, active ? KR_C_ON : KR_C_DIM);
}

static void kr_render_btns(Kr *s) {
    kr_style_btn(s->b_light, s->l_light, 0, s->eco);
    kr_style_btn(s->b_wake, s->l_wake, s->keep_on, s->eco);
    kr_style_btn(s->b_vib, s->l_vib, s->vibe, s->eco);
    if (s->eco) {
        set_border_width(s->b_eco, 0);
        set_text_color(s->l_eco, KR_C_ULTRA_DIM);                /* keep a faint exit target visible in Eco mode */
    } else {
        set_border_width(s->b_eco, 1);
        kr_set_border_color(s->b_eco, KR_C_BORDER);
        set_text_color(s->l_eco, KR_C_DIM);
    }
}

static void kr_apply_eco(Kr *s) {
    if (s->eco) {
        lv_obj_add_flag(s->l_title, FL_HIDDEN);
        lv_obj_add_flag(s->l_hint1, FL_HIDDEN);
        lv_obj_add_flag(s->l_action, FL_HIDDEN);
        lv_obj_add_flag(s->l_info, FL_HIDDEN);
        lv_obj_add_flag(s->l_link, FL_HIDDEN);
        lv_obj_add_flag(s->l_hint2, FL_HIDDEN);
        lv_obj_add_flag(s->l_light, FL_HIDDEN);
        lv_obj_add_flag(s->l_wake, FL_HIDDEN);
        lv_obj_add_flag(s->l_vib, FL_HIDDEN);
        set_border_width(s->card, 0);
        lv_obj_clear_flag(s->dot, FL_HIDDEN);
        kr_render_dot(s);
    } else {
        lv_obj_clear_flag(s->l_title, FL_HIDDEN);
        lv_obj_clear_flag(s->l_hint1, FL_HIDDEN);
        lv_obj_clear_flag(s->l_action, FL_HIDDEN);
        lv_obj_clear_flag(s->l_info, FL_HIDDEN);
        lv_obj_clear_flag(s->l_link, FL_HIDDEN);
        lv_obj_clear_flag(s->l_hint2, FL_HIDDEN);
        lv_obj_clear_flag(s->l_light, FL_HIDDEN);
        lv_obj_clear_flag(s->l_wake, FL_HIDDEN);
        lv_obj_clear_flag(s->l_vib, FL_HIDDEN);
        set_border_width(s->card, 1);
        kr_set_border_color(s->card, KR_C_BORDER);
        lv_obj_add_flag(s->dot, FL_HIDDEN);
    }
    kr_render_btns(s);
}

static void kr_hide_bar(Kr *s) {
    lv_obj_add_flag(s->bar, FL_HIDDEN);
    lv_obj_set_width(s->bar, 0);
    if (!s->eco) kr_set_border_color(s->card, KR_C_BORDER);
}

static void kr_set_status(Kr *s, const char *msg, u16 color) {
    set_txt(s->l_action, s->t_action, msg);
    set_text_color(s->l_action, color);
    s->status_active = 1;
    s->status_t = lv_tick_get();
    kr_render_dot(s);
    kr_sync_timer(s);
}

static void kr_send_cmd(Kr *s, const char *cmd, u32 len, const char *label, u32 motor_id) {
    s->link_ok = kr_phone_linked() ? 1 : 0;
    kr_render_link(s);
    if (!s->link_ok) {
        kr_set_status(s, "NO LINK", KR_C_WARN);
        kr_buzz(s, 4);
        return;
    }
    kr_send_reply(KR_SEQ_ID, cmd, len);
    s->sent++;
    kr_render_info(s);
    kr_set_status(s, label, KR_C_TEXT);
    kr_buzz(s, motor_id);
}

static void kr_card_event(lv_event_t *e) {
    Kr *s = (Kr *)lv_event_get_user_data(e);
    u32 code = lv_event_get_code(e);
    if (code == EV_PRESSED) {
        kr_touch(s);
        s->pressing = 1;
        s->lp_fired = 0;
        s->press_t = lv_tick_get();
        if (!s->eco) kr_set_border_color(s->card, KR_C_ON);
        kr_sync_timer(s);
    } else if (code == KR_EV_PRESS_LOST || code == KR_EV_RELEASED) {
        s->pressing = 0;
        kr_hide_bar(s);
        kr_sync_timer(s);
    } else if (code == EV_CLICKED) {
        kr_touch(s);
        s->pressing = 0;
        kr_hide_bar(s);
        if (s->lp_fired) { s->lp_fired = 0; kr_sync_timer(s); return; }    /* release after hold/gesture must not also trigger NEXT */
        kr_send_cmd(s, "KR:NEXT", 7, "NEXT", 1);
        kr_sync_timer(s);
    }
}

/* Handles swipe left (ToggleFrontlight) and swipe up/down (Prev). Right swipe (2) is left for hub.c back navigation. */
static void kr_gesture_event(lv_event_t *e) {
    if (lv_event_get_code(e) != EV_GESTURE) return;
    u32 dir = lv_indev_get_gesture_dir(lv_indev_get_act());
    if (dir != 1 && dir != 4 && dir != 8) return;
    Kr *s = (Kr *)lv_event_get_user_data(e);
    kr_touch(s);
    if (s->pressing) { s->pressing = 0; s->lp_fired = 1; kr_hide_bar(s); }
    if (dir == 1) kr_send_cmd(s, "KR:FL", 5, "LIGHT", 1);
    else kr_send_cmd(s, "KR:PREV", 7, "PREV", 4);
    ui_gesture_consume();
    kr_sync_timer(s);
}

static void kr_btn_event(lv_event_t *e) {
    Kr *s = (Kr *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;
    kr_touch(s);
    if (t == s->b_light) {
        kr_send_cmd(s, "KR:FL", 5, "LIGHT", 1);
    } else if (t == s->b_eco) {
        s->eco = (u8)(!s->eco);
        kr_apply_eco(s);
        kr_mark_dirty(s);
        if (!s->eco) kr_set_status(s, "NORMAL", KR_C_ON);
        kr_buzz(s, 1);
    } else if (t == s->b_wake) {
        s->keep_on = (u8)(!s->keep_on);
        kr_set_screen_off_off(s->keep_on);
        if (s->keep_on) kr_keepalive();
        kr_render_btns(s);
        kr_mark_dirty(s);
        kr_set_status(s, s->keep_on ? "WAKE ON" : "SLEEP", s->keep_on ? KR_C_ON : KR_C_DIM);
        kr_buzz(s, 1);
    } else if (t == s->b_vib) {
        s->vibe = (u8)(!s->vibe);
        kr_render_btns(s);
        kr_mark_dirty(s);
        kr_set_status(s, s->vibe ? "VIB ON" : "VIB OFF", s->vibe ? KR_C_ON : KR_C_DIM);
        if (s->vibe) motor_once(1, 1);
    }
    kr_sync_timer(s);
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
    u32 clear_ms = s->eco ? KR_FLASH_MS : KR_STATUS_MS;
    if (s->status_active && now - s->status_t >= clear_ms) {
        s->status_active = 0;
        set_txt(s->l_action, s->t_action, "READY");
        set_text_color(s->l_action, KR_C_TEXT);
        kr_render_dot(s);
    }
    if (s->keep_on && now - s->act_t >= KR_WAKE_TIMEOUT_MS) {
        s->keep_on = 0;
        kr_set_screen_off_off(0);
        kr_render_btns(s);
        kr_mark_dirty(s);
        kr_set_status(s, "SLEEP", KR_C_DIM);
    }
    if (s->dirty && now - s->dirty_t >= KR_SAVE_MS) kr_flush(s);
    if (now - s->shift_t >= KR_SHIFT_MS) {
        s->shift_t = now;
        s->shift_idx = (u8)((s->shift_idx + 1) & 7);
        kr_apply_shift(s);
    }
    if (!s->pressing) {
        u8 linked = kr_phone_linked() ? 1 : 0;
        if (linked != s->link_ok) { s->link_ok = linked; kr_render_link(s); }
        if (s->keep_on) kr_keepalive();
    }
    kr_sync_timer(s);
}

static lv_obj_t *kr_card_text(lv_obj_t *parent, i32 y, const void *font, u16 color, const char *text) {
    lv_obj_t *l = mk_text(parent, 0, y, 254, font, color, ALIGN_CENTER, text);
    lv_obj_clear_flag(l, FL_CLICKABLE);
    return l;
}

static lv_obj_t *kr_outline_btn(lv_obj_t *parent, i32 x, i32 y, i32 w, const char *text, lv_obj_t **lab, Kr *s) {
    lv_obj_t *b = mk_box(parent, x, y, w, 46, 23, C_BLACK);
    set_border_width(b, 1);
    kr_set_border_color(b, KR_C_BORDER);
    lv_obj_t *l = mk_text(b, 0, 10, w, FT_SMALL, KR_C_DIM, ALIGN_CENTER, text);
    lv_obj_clear_flag(l, FL_CLICKABLE);
    if (lab) *lab = l;
    lv_obj_add_event_cb(b, kr_btn_event, 0, s);
    return b;
}

static void *koreader_create(lv_obj_t *root) {
    Kr *s = (Kr *)app_malloc(sizeof(Kr)); if (!s) return 0;
    fill8(s, 0, sizeof(Kr));
    s->vibe = 1;                                                 /* vibration enabled by default */
    KrFile f;
    if (blob_load(KR_PATH, &f, sizeof f) && f.magic == KR_MAGIC) {
        s->keep_on = f.keep_on ? 1 : 0;
        s->vibe = f.vibe ? 1 : 0;
        s->eco = f.eco ? 1 : 0;
    }
    u32 now = lv_tick_get();
    s->shift_t = now;
    s->act_t = now;
    if (s->keep_on) { kr_set_screen_off_off(1); kr_keepalive(); }
    s->link_ok = kr_phone_linked() ? 1 : 0;

    lv_obj_add_event_cb(root, kr_gesture_event, 0, s);

    s->l_title = mk_text(root, 0, 8, SCREEN_W, FT_SMALL, KR_C_DIM, ALIGN_CENTER, "KOReader");

    s->card = mk_box(root, 1, 38, 254, 248, 24, C_BLACK);
    set_border_width(s->card, 1);
    kr_set_border_color(s->card, KR_C_BORDER);
    lv_obj_add_event_cb(s->card, kr_card_event, 0, s);

    s->l_hint1 = kr_card_text(s->card, 18, FT_SMALL, KR_C_DIM, "Tap: Next | < Light");
    s->l_action = kr_card_text(s->card, 68, FT_POINT, KR_C_TEXT, "READY");
    s->l_info = kr_card_text(s->card, 128, FT_SMALL, KR_C_DIM, "");
    s->l_link = kr_card_text(s->card, 160, FT_SMALL, KR_C_DIM, "");
    s->l_hint2 = kr_card_text(s->card, 198, FT_SMALL, KR_C_DIM, "Hold 2s / ^v: Prev");
    s->bar = mk_box(s->card, 20, 232, 0, 6, 3, KR_C_ON);
    lv_obj_clear_flag(s->bar, FL_CLICKABLE);
    lv_obj_add_flag(s->bar, FL_HIDDEN);

    s->dot = mk_box(s->card, 124, 24, 6, 6, 3, KR_C_ON);
    lv_obj_clear_flag(s->dot, FL_CLICKABLE);
    lv_obj_add_flag(s->dot, FL_HIDDEN);

    s->b_light = kr_outline_btn(root, 6, 296, 118, "Light", &s->l_light, s);
    s->b_eco   = kr_outline_btn(root, 132, 296, 118, "Eco", &s->l_eco, s);
    s->b_wake  = kr_outline_btn(root, 6, 348, 118, "Wake", &s->l_wake, s);
    s->b_vib   = kr_outline_btn(root, 132, 348, 118, "Vib", &s->l_vib, s);

    kr_render_info(s);
    kr_render_link(s);
    kr_apply_eco(s);
    s->timer_ms = KR_TIMER_IDLE_MS;
    s->timer = lv_timer_create(kr_tick, KR_TIMER_IDLE_MS, s);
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
