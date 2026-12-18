use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::f32::consts::PI;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum GestureAction {
    CloseTab,
    CloseAllTabs,
    RestoreClosedTab,
    NextTab,
    PrevTab,
    GoBack,
    GoForward,
    Reload,
    ReloadGroup,
    OpenBookmarks,
    EnterFullscreen,
    ExitFullscreen,
    ScrollTop,
    ScrollBottom,
    NewTab,
    ShowTabList,
    ToggleDesktopMode,
    FindInPage,
    FocusSearch,
    #[serde(other)]
    None,
}

impl GestureAction {
    pub fn label_ja(&self) -> &'static str {
        match self {
            GestureAction::CloseTab => "タブを閉じる",
            GestureAction::CloseAllTabs => "すべてのタブを閉じる",
            GestureAction::RestoreClosedTab => "閉じたタブを復元",
            GestureAction::NextTab => "次のタブ",
            GestureAction::PrevTab => "前のタブ",
            GestureAction::GoBack => "戻る",
            GestureAction::GoForward => "進む",
            GestureAction::Reload => "ページを更新",
            GestureAction::ReloadGroup => "タブグループごと更新",
            GestureAction::OpenBookmarks => "ブックマーク画面を開く",
            GestureAction::EnterFullscreen => "全画面表示",
            GestureAction::ExitFullscreen => "全画面を解除",
            GestureAction::ScrollTop => "ページ先頭へ",
            GestureAction::ScrollBottom => "ページ末尾へ",
            GestureAction::NewTab => "新規タブ",
            GestureAction::ShowTabList => "タブ一覧",
            GestureAction::ToggleDesktopMode => "PC版表示切替",
            GestureAction::FindInPage => "ページ内検索",
            GestureAction::FocusSearch => "検索",
            GestureAction::None => "未割り当て",
        }
    }

    pub fn all_assignable() -> &'static [GestureAction] {
        &[
            GestureAction::CloseTab,
            GestureAction::CloseAllTabs,
            GestureAction::RestoreClosedTab,
            GestureAction::NextTab,
            GestureAction::PrevTab,
            GestureAction::GoBack,
            GestureAction::GoForward,
            GestureAction::Reload,
            GestureAction::ReloadGroup,
            GestureAction::OpenBookmarks,
            GestureAction::EnterFullscreen,
            GestureAction::ExitFullscreen,
            GestureAction::ScrollTop,
            GestureAction::ScrollBottom,
            GestureAction::NewTab,
            GestureAction::ShowTabList,
            GestureAction::ToggleDesktopMode,
            GestureAction::FindInPage,
            GestureAction::FocusSearch,
            GestureAction::None,
        ]
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GestureResult {
    pub pattern: String,
    pub action: GestureAction,
    pub label: String,
}

pub const GESTURE_TOGGLE_KEYS: &[&str] = &[
    "swipe_tab",
    "edge_continuous_tab",
    "back_forward",
    "close_tab",
    "close_all_tabs",
    "restore_tab",
    "new_tab",
    "reload",
    "reload_group",
    "open_bookmarks",
    "focus_search",
    "toggle_fullscreen",
];

pub fn default_gesture_toggles() -> HashMap<String, bool> {
    GESTURE_TOGGLE_KEYS
        .iter()
        .map(|&k| (k.to_string(), true))
        .collect()
}

/// Official Sleipnir Mobile (Android) standard touch gesture mappings.
pub fn default_gesture_map() -> HashMap<String, GestureAction> {
    let mut map = HashMap::new();
    map.insert("L".to_string(), GestureAction::NextTab);
    map.insert("R".to_string(), GestureAction::PrevTab);
    map.insert("UL".to_string(), GestureAction::GoBack);           // 上→左: 戻る
    map.insert("UR".to_string(), GestureAction::GoForward);        // 上→右: 進む
    map.insert("DR".to_string(), GestureAction::CloseTab);         // L字 (下→右): タブを閉じる
    map.insert("DRDR".to_string(), GestureAction::CloseAllTabs);   // L字を2回: すべてのタブを閉じる
    map.insert("DRU".to_string(), GestureAction::RestoreClosedTab);// U字: 閉じたタブを復元
    map.insert("DL".to_string(), GestureAction::NewTab);           // 逆L字 (下→左): 新規タブ
    map.insert("CIRCLE".to_string(), GestureAction::Reload);       // 時計回りの円: ページを更新
    map.insert("CIRCLE2".to_string(), GestureAction::ReloadGroup); // 時計回りの円を2周: タブグループごと更新
    map.insert("UD_BOTTOM".to_string(), GestureAction::OpenBookmarks); // 上→下で画面外まで: ブックマーク画面を開く
    map.insert("S".to_string(), GestureAction::FocusSearch);       // ジグザグのS字: 検索
    map.insert("DIAG_TR".to_string(), GestureAction::EnterFullscreen); // 左下角から対角線: 全画面
    map.insert("DIAG_BL".to_string(), GestureAction::ExitFullscreen);  // 右上角から対角線: 全画面を解除
    map
}

pub fn toggle_key_for_pattern(pattern: &str) -> Option<&'static str> {
    match pattern {
        "L" | "R" => Some("swipe_tab"),
        "UL" | "UR" => Some("back_forward"),
        "DR" => Some("close_tab"),
        "DRDR" => Some("close_all_tabs"),
        "DRU" => Some("restore_tab"),
        "DL" => Some("new_tab"),
        "CIRCLE" => Some("reload"),
        "CIRCLE2" => Some("reload_group"),
        "UD_BOTTOM" => Some("open_bookmarks"),
        "S" => Some("focus_search"),
        "DIAG_TR" | "DIAG_BL" => Some("toggle_fullscreen"),
        _ => None,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Dir {
    Up,
    Down,
    Left,
    Right,
}

impl Dir {
    fn ch(self) -> char {
        match self {
            Dir::Up => 'U',
            Dir::Down => 'D',
            Dir::Left => 'L',
            Dir::Right => 'R',
        }
    }
}

/// Backward-compatible recognition using default bounds (360x720 dp) and all toggles enabled.
pub fn recognize_gesture(
    points_flat: &[f32],
    sensitivity: f32,
    gesture_map: &HashMap<String, GestureAction>,
) -> GestureResult {
    let toggles = default_gesture_toggles();
    recognize_sleipnir_gesture(points_flat, 360.0, 720.0, sensitivity, gesture_map, &toggles, false)
}

/// Full Sleipnir Mobile 12-gesture recognition with view bounds and per-gesture toggles.
pub fn recognize_sleipnir_gesture(
    points_flat: &[f32],
    view_w_dp: f32,
    view_h_dp: f32,
    sensitivity: f32,
    gesture_map: &HashMap<String, GestureAction>,
    toggles: &HashMap<String, bool>,
    allow_disabled_for_record: bool,
) -> GestureResult {
    if points_flat.len() < 4 || points_flat.len() % 2 != 0 {
        return none_result();
    }
    if !points_flat.iter().all(|v| v.is_finite()) {
        return none_result();
    }

    let is_enabled = |pat: &str| -> bool {
        if allow_disabled_for_record {
            return true;
        }
        match toggle_key_for_pattern(pat) {
            Some(k) => *toggles.get(k).unwrap_or(&true),
            None => true,
        }
    };

    // 1. Diagonal from bottom-left or top-right corner (Full screen toggle)
    if let Some(diag_pat) = detect_corner_diagonal(points_flat, view_w_dp, view_h_dp) {
        if !is_enabled(diag_pat) {
            return GestureResult {
                pattern: diag_pat.to_string(),
                action: GestureAction::None,
                label: GestureAction::None.label_ja().to_string(),
            };
        }
        let action = gesture_map
            .get(diag_pat)
            .copied()
            .unwrap_or_else(|| if diag_pat == "DIAG_TR" { GestureAction::EnterFullscreen } else { GestureAction::ExitFullscreen });
        return GestureResult {
            pattern: diag_pat.to_string(),
            action,
            label: action.label_ja().to_string(),
        };
    }

    // 2. Clockwise circles (1 loop = reload, 2 loops = reload group)
    if let Some(circle_pat) = detect_clockwise_circles(points_flat) {
        if !is_enabled(circle_pat) {
            return GestureResult {
                pattern: circle_pat.to_string(),
                action: GestureAction::None,
                label: GestureAction::None.label_ja().to_string(),
            };
        }
        let action = gesture_map.get(circle_pat).copied().unwrap_or(GestureAction::None);
        return GestureResult {
            pattern: circle_pat.to_string(),
            action,
            label: action.label_ja().to_string(),
        };
    }

    // 3. Zigzag S-shape (Search)
    if is_s_shape(points_flat, sensitivity) {
        if !is_enabled("S") {
            return GestureResult {
                pattern: "S".to_string(),
                action: GestureAction::None,
                label: GestureAction::None.label_ja().to_string(),
            };
        }
        let action = gesture_map.get("S").copied().unwrap_or(GestureAction::FocusSearch);
        return GestureResult {
            pattern: "S".to_string(),
            action,
            label: action.label_ja().to_string(),
        };
    }

    // 4. Quantized orthogonal strokes (L, R, UL, UR, DR, DRDR, DRU, DL, UD_BOTTOM)
    let mut pattern = quantize_pattern(points_flat, sensitivity);
    if pattern == "UD" && view_h_dp > 100.0 {
        let ey = points_flat[points_flat.len() - 1];
        if ey >= view_h_dp * 0.94 {
            pattern = "UD_BOTTOM".to_string();
        }
    }

    if !is_enabled(&pattern) {
        return GestureResult {
            pattern,
            action: GestureAction::None,
            label: GestureAction::None.label_ja().to_string(),
        };
    }

    let action = gesture_map
        .get(&pattern)
        .copied()
        .unwrap_or(GestureAction::None);
    GestureResult {
        pattern,
        action,
        label: action.label_ja().to_string(),
    }
}

fn none_result() -> GestureResult {
    GestureResult {
        pattern: String::new(),
        action: GestureAction::None,
        label: GestureAction::None.label_ja().to_string(),
    }
}

fn detect_corner_diagonal(points_flat: &[f32], view_w_dp: f32, view_h_dp: f32) -> Option<&'static str> {
    if view_w_dp < 120.0 || view_h_dp < 160.0 || points_flat.len() < 4 {
        return None;
    }
    let sx = points_flat[0];
    let sy = points_flat[1];
    let ex = points_flat[points_flat.len() - 2];
    let ey = points_flat[points_flat.len() - 1];
    let dx = ex - sx;
    let dy = ey - sy;
    let direct_len = (dx * dx + dy * dy).sqrt();
    if direct_len < 90.0 {
        return None;
    }

    // M-2: Verify path straightness so corner-bent UR/DL strokes don't masquerade as diagonals
    let mut total_len = 0.0_f32;
    let mut i = 2;
    while i + 1 < points_flat.len() {
        let px = points_flat[i - 2];
        let py = points_flat[i - 1];
        let cx = points_flat[i];
        let cy = points_flat[i + 1];
        total_len += ((cx - px).powi(2) + (cy - py).powi(2)).sqrt();
        i += 2;
    }
    if total_len <= 0.0 || (direct_len / total_len) < 0.85 {
        return None;
    }

    let corner_dp = (view_w_dp.min(view_h_dp) * 0.22).clamp(44.0, 64.0);
    let min_travel = 65.0;

    // Bottom-left corner -> Top-right (Enter Fullscreen)
    if sx <= corner_dp && sy >= view_h_dp - corner_dp && dx >= min_travel && dy <= -min_travel {
        let ratio = dx.abs() / dy.abs().max(1.0);
        if (0.45..=2.2).contains(&ratio) {
            return Some("DIAG_TR");
        }
    }
    // Top-right corner -> Bottom-left (Exit Fullscreen)
    if sx >= view_w_dp - corner_dp && sy <= corner_dp && dx <= -min_travel && dy >= min_travel {
        let ratio = dx.abs() / dy.abs().max(1.0);
        if (0.45..=2.2).contains(&ratio) {
            return Some("DIAG_BL");
        }
    }
    None
}

fn detect_clockwise_circles(points_flat: &[f32]) -> Option<&'static str> {
    if points_flat.len() < 10 {
        return None;
    }
    let mut min_x = f32::MAX;
    let mut max_x = f32::MIN;
    let mut min_y = f32::MAX;
    let mut max_y = f32::MIN;
    let mut sum_x = 0.0_f32;
    let mut sum_y = 0.0_f32;
    let count = points_flat.len() / 2;

    for i in 0..count {
        let x = points_flat[i * 2];
        let y = points_flat[i * 2 + 1];
        min_x = min_x.min(x);
        max_x = max_x.max(x);
        min_y = min_y.min(y);
        max_y = max_y.max(y);
        sum_x += x;
        sum_y += y;
    }

    let width = max_x - min_x;
    let height = max_y - min_y;
    if width < 45.0 || height < 45.0 {
        return None;
    }

    let cx = sum_x / count as f32;
    let cy = sum_y / count as f32;

    // Accumulate signed angle around centroid (screen coords: +x right, +y down => clockwise is positive delta)
    let mut total_angle = 0.0_f32;
    let mut prev_angle: Option<f32> = None;

    for i in 0..count {
        let dx = points_flat[i * 2] - cx;
        let dy = points_flat[i * 2 + 1] - cy;
        if dx * dx + dy * dy < 100.0 {
            continue;
        }
        let ang = dy.atan2(dx);
        if let Some(pa) = prev_angle {
            let mut delta = ang - pa;
            if delta > PI {
                delta -= 2.0 * PI;
            } else if delta < -PI {
                delta += 2.0 * PI;
            }
            total_angle += delta;
        }
        prev_angle = Some(ang);
    }

    let deg = total_angle.to_degrees();
    let sx = points_flat[0];
    let sy = points_flat[1];
    let ex = points_flat[points_flat.len() - 2];
    let ey = points_flat[points_flat.len() - 1];
    let close_dist_sq = (ex - sx) * (ex - sx) + (ey - sy) * (ey - sy);
    let max_gap = (width.max(height) * 0.70).max(55.0);
    let is_closed = close_dist_sq <= max_gap * max_gap;

    // M-1: Require >= 620 deg for 2-loop circle (avoid 1.5 loops triggering) and closed endpoints
    if deg >= 620.0 && is_closed {
        return Some("CIRCLE2");
    }

    if (290.0..=480.0).contains(&deg) && is_closed {
        return Some("CIRCLE");
    }

    None
}

fn is_s_shape(points_flat: &[f32], sensitivity: f32) -> bool {
    if points_flat.len() < 8 || points_flat.len() % 2 != 0 {
        return false;
    }
    let sens = sensitivity.clamp(0.4, 2.5);
    let min_x_seg = (22.0 / sens).max(14.0);
    let min_width = (34.0 / sens).max(20.0);
    let min_height = (55.0 / sens).max(36.0);

    let sx = points_flat[0];
    let sy = points_flat[1];
    let ey = points_flat[points_flat.len() - 1];

    let total_dy = ey - sy;
    if total_dy < min_height {
        return false;
    }

    let mut prev_y = sy;
    let mut min_x = sx;
    let mut max_x = sx;
    let mut cur_dir: i8 = 0; // -1 = Left, +1 = Right
    let mut seg_count = 0usize;
    let mut extreme_x = sx;

    let mut i = 2;
    while i + 1 < points_flat.len() {
        let x = points_flat[i];
        let y = points_flat[i + 1];
        i += 2;
        if y < prev_y - 22.0 {
            return false;
        }
        prev_y = prev_y.max(y);
        min_x = min_x.min(x);
        max_x = max_x.max(x);

        match cur_dir {
            0 => {
                let dx = x - extreme_x;
                if dx <= -min_x_seg {
                    cur_dir = -1;
                    seg_count = 1;
                    extreme_x = x;
                } else if dx >= min_x_seg {
                    return false;
                }
            }
            -1 => {
                if x < extreme_x {
                    extreme_x = x;
                } else if x - extreme_x >= min_x_seg {
                    if seg_count == 1 {
                        cur_dir = 1;
                        seg_count = 2;
                        extreme_x = x;
                    } else {
                        return false;
                    }
                }
            }
            1 => {
                if x > extreme_x {
                    extreme_x = x;
                } else if extreme_x - x >= min_x_seg {
                    cur_dir = -1;
                    seg_count = 3;
                    extreme_x = x;
                }
            }
            _ => return false,
        }
    }

    let width = max_x - min_x;
    seg_count == 3 && width >= min_width && (width / total_dy) >= 0.30
}

fn quantize_pattern(points_flat: &[f32], sensitivity: f32) -> String {
    let sens = sensitivity.clamp(0.4, 2.5);
    // H-1: Minimum stroke length per segment with absolute 18dp floor to prevent scroll-tail false triggers
    let min_step = (32.0 / sens).max(18.0);
    let min_step_sq = min_step * min_step;
    let axis_ratio = 1.40_f32;

    let mut dirs: Vec<Dir> = Vec::with_capacity(6);
    let mut anchor_x = points_flat[0];
    let mut anchor_y = points_flat[1];

    let mut i = 2;
    while i + 1 < points_flat.len() {
        let x = points_flat[i];
        let y = points_flat[i + 1];
        i += 2;

        let dx = x - anchor_x;
        let dy = y - anchor_y;
        let dist_sq = dx * dx + dy * dy;
        if dist_sq < min_step_sq {
            continue;
        }

        let abs_x = dx.abs();
        let abs_y = dy.abs();
        let dir = if abs_x >= abs_y * axis_ratio {
            if dx > 0.0 { Dir::Right } else { Dir::Left }
        } else if abs_y >= abs_x * axis_ratio {
            if dy > 0.0 { Dir::Down } else { Dir::Up }
        } else {
            continue;
        };

        anchor_x = x;
        anchor_y = y;

        if dirs.last().copied() != Some(dir) {
            dirs.push(dir);
            if dirs.len() > 4 {
                return String::new();
            }
        }
    }

    dirs.into_iter().map(Dir::ch).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_official_12_gestures() {
        let map = default_gesture_map();
        let toggles = default_gesture_toggles();

        // L字 (DR) -> CloseTab
        let dr = [100.0, 100.0, 100.0, 180.0, 180.0, 180.0];
        assert_eq!(recognize_sleipnir_gesture(&dr, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::CloseTab);

        // L字2回 (DRDR) -> CloseAllTabs
        let drdr = [50.0, 50.0, 50.0, 110.0, 110.0, 110.0, 110.0, 170.0, 170.0, 170.0];
        assert_eq!(recognize_sleipnir_gesture(&drdr, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::CloseAllTabs);

        // U字 (DRU) -> RestoreClosedTab
        let dru = [100.0, 100.0, 100.0, 180.0, 180.0, 180.0, 180.0, 100.0];
        assert_eq!(recognize_sleipnir_gesture(&dru, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::RestoreClosedTab);

        // 逆L字 (DL) -> NewTab
        let dl = [180.0, 100.0, 180.0, 180.0, 100.0, 180.0];
        assert_eq!(recognize_sleipnir_gesture(&dl, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::NewTab);

        // 上→左 (UL) -> GoBack, 上→右 (UR) -> GoForward
        let ul = [180.0, 200.0, 180.0, 120.0, 100.0, 120.0];
        assert_eq!(recognize_sleipnir_gesture(&ul, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::GoBack);
        let ur = [100.0, 200.0, 100.0, 120.0, 180.0, 120.0];
        assert_eq!(recognize_sleipnir_gesture(&ur, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::GoForward);

        // 上→下で画面外まで (UD_BOTTOM) -> OpenBookmarks (ey >= 94% of view_h)
        let ud_bot = [180.0, 400.0, 180.0, 250.0, 180.0, 695.0];
        assert_eq!(recognize_sleipnir_gesture(&ud_bot, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::OpenBookmarks);

        // 左下角から対角線 -> EnterFullscreen, 右上角から対角線 -> ExitFullscreen
        let diag_tr = [20.0, 690.0, 180.0, 500.0];
        assert_eq!(recognize_sleipnir_gesture(&diag_tr, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::EnterFullscreen);
        let diag_bl = [340.0, 20.0, 180.0, 200.0];
        assert_eq!(recognize_sleipnir_gesture(&diag_bl, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::ExitFullscreen);

        // 角から直角に曲げた UR は対角線に誤認されず GoForward になること
        let corner_ur = [20.0, 690.0, 20.0, 520.0, 180.0, 520.0];
        assert_eq!(recognize_sleipnir_gesture(&corner_ur, 360.0, 720.0, 1.0, &map, &toggles, false).action, GestureAction::GoForward);
    }

    #[test]
    fn test_clockwise_circle_1_and_2_loops() {
        let map = default_gesture_map();
        let toggles = default_gesture_toggles();
        // Generate 1 loop (16 points)
        let mut pts1 = Vec::new();
        for k in 0..=16 {
            let ang = (k as f32) * (2.0 * PI / 16.0);
            pts1.push(180.0 + 50.0 * ang.cos());
            pts1.push(300.0 + 50.0 * ang.sin());
        }
        let r1 = recognize_sleipnir_gesture(&pts1, 360.0, 720.0, 1.0, &map, &toggles, false);
        assert_eq!(r1.pattern, "CIRCLE");
        assert_eq!(r1.action, GestureAction::Reload);

        // Generate 2 loops (32 points)
        let mut pts2 = Vec::new();
        for k in 0..=32 {
            let ang = (k as f32) * (2.0 * PI / 16.0);
            pts2.push(180.0 + 50.0 * ang.cos());
            pts2.push(300.0 + 50.0 * ang.sin());
        }
        let r2 = recognize_sleipnir_gesture(&pts2, 360.0, 720.0, 1.0, &map, &toggles, false);
        assert_eq!(r2.pattern, "CIRCLE2");
        assert_eq!(r2.action, GestureAction::ReloadGroup);
    }

    #[test]
    fn test_s_shape_and_toggle_off() {
        let map = default_gesture_map();
        let mut toggles = default_gesture_toggles();
        let zigzag_s = [150.0, 100.0, 115.0, 130.0, 165.0, 165.0, 115.0, 200.0];
        let r = recognize_sleipnir_gesture(&zigzag_s, 360.0, 720.0, 1.0, &map, &toggles, false);
        assert_eq!(r.pattern, "S");
        assert_eq!(r.action, GestureAction::FocusSearch);

        // Turn off focus_search toggle -> disabled
        toggles.insert("focus_search".to_string(), false);
        let r_off = recognize_sleipnir_gesture(&zigzag_s, 360.0, 720.0, 1.0, &map, &toggles, false);
        assert_eq!(r_off.action, GestureAction::None);
    }
}
