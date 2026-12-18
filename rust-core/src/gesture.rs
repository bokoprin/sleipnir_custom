use serde::{Deserialize, Serialize};
use std::collections::HashMap;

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
            GestureAction::Reload => "再読み込み",
            GestureAction::ScrollTop => "ページ先頭へ",
            GestureAction::ScrollBottom => "ページ末尾へ",
            GestureAction::NewTab => "新しいタブ",
            GestureAction::ShowTabList => "タブ一覧",
            GestureAction::ToggleDesktopMode => "PC版表示切替",
            GestureAction::FindInPage => "ページ内検索",
            GestureAction::FocusSearch => "検索 / URL入力",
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

/// Official Sleipnir Mobile (Android) standard touch gesture mappings.
pub fn default_gesture_map() -> HashMap<String, GestureAction> {
    let mut map = HashMap::new();
    map.insert("DR".to_string(), GestureAction::CloseTab);         // L字: タブを閉じる
    map.insert("DRU".to_string(), GestureAction::RestoreClosedTab); // U字: 閉じたタブを復元
    map.insert("DRDR".to_string(), GestureAction::CloseAllTabs);   // 階段L字: すべてのタブを閉じる
    map.insert("UR".to_string(), GestureAction::GoBack);           // 逆L字: 戻る
    map.insert("UL".to_string(), GestureAction::GoForward);        // 上→左: 進む
    map.insert("DL".to_string(), GestureAction::NewTab);           // 下→左: 新しいタブ
    map.insert("L".to_string(), GestureAction::NextTab);           // 左スワイプ: 次のタブ
    map.insert("R".to_string(), GestureAction::PrevTab);           // 右スワイプ: 前のタブ
    map.insert("CIRCLE".to_string(), GestureAction::Reload);       // 時計回りの円: 再読み込み
    map.insert("S".to_string(), GestureAction::FocusSearch);       // S字: 検索 / URL入力
    map.insert("UD".to_string(), GestureAction::Reload);           // 上→下: 再読み込み
    map.insert("DU".to_string(), GestureAction::ScrollTop);        // 下→上: 先頭へ
    map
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

/// Recognizes Sleipnir touch gestures from flat `[x0, y0, x1, y1, ...]` dp coordinates.
pub fn recognize_gesture(
    points_flat: &[f32],
    sensitivity: f32,
    gesture_map: &HashMap<String, GestureAction>,
) -> GestureResult {
    let allow_s = gesture_map
        .get("S")
        .copied()
        .unwrap_or(GestureAction::None)
        != GestureAction::None;
    recognize_gesture_with_options(points_flat, sensitivity, gesture_map, allow_s)
}

/// Recognizes gestures with explicit S-shape toggle (used by the gesture recorder UI).
pub fn recognize_gesture_with_options(
    points_flat: &[f32],
    sensitivity: f32,
    gesture_map: &HashMap<String, GestureAction>,
    allow_s: bool,
) -> GestureResult {
    let pattern = quantize_pattern(points_flat, sensitivity, allow_s);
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

fn is_clockwise_circle(dirs: &[Dir], points_flat: &[f32]) -> bool {
    if dirs.len() != 4 || !is_cw_sequence(dirs) || points_flat.len() < 8 {
        return false;
    }
    let sx = points_flat[0];
    let sy = points_flat[1];
    let ex = points_flat[points_flat.len() - 2];
    let ey = points_flat[points_flat.len() - 1];

    let mut min_x = sx;
    let mut max_x = sx;
    let mut min_y = sy;
    let mut max_y = sy;
    let mut i = 2;
    while i + 1 < points_flat.len() {
        let x = points_flat[i];
        let y = points_flat[i + 1];
        min_x = min_x.min(x);
        max_x = max_x.max(x);
        min_y = min_y.min(y);
        max_y = max_y.max(y);
        i += 2;
    }
    let width = max_x - min_x;
    let height = max_y - min_y;
    if width < 45.0 || height < 45.0 {
        return false;
    }
    let close_dist_sq = (ex - sx) * (ex - sx) + (ey - sy) * (ey - sy);
    let max_gap = (width.max(height) * 0.65).max(50.0);
    close_dist_sq <= max_gap * max_gap
}

fn is_cw_sequence(dirs: &[Dir]) -> bool {
    dirs.windows(2).all(|w| {
        matches!(
            (w[0], w[1]),
            (Dir::Right, Dir::Down)
                | (Dir::Down, Dir::Left)
                | (Dir::Left, Dir::Up)
                | (Dir::Up, Dir::Right)
        )
    })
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
    let ex = points_flat[points_flat.len() - 2];
    let ey = points_flat[points_flat.len() - 1];
    if !sx.is_finite() || !sy.is_finite() || !ex.is_finite() || !ey.is_finite() {
        return false;
    }

    let total_dy = ey - sy;
    if total_dy < min_height {
        return false;
    }

    // Track actual extrema (min_x / max_x) to avoid sampling-dependent anchor drift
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
        if !x.is_finite() || !y.is_finite() {
            return false;
        }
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
                    // Must start by going Left (7 o'clock), not Right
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
                        // More than 3 segments (L -> R -> L -> R)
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

fn quantize_pattern(points_flat: &[f32], sensitivity: f32, allow_s: bool) -> String {
    if points_flat.len() < 4 || points_flat.len() % 2 != 0 {
        return String::new();
    }
    if !points_flat[0].is_finite() || !points_flat[1].is_finite() {
        return String::new();
    }

    if allow_s && is_s_shape(points_flat, sensitivity) {
        return "S".to_string();
    }

    let sens = sensitivity.clamp(0.4, 2.5);
    let min_step = 26.0 / sens;
    let min_step_sq = min_step * min_step;
    let axis_ratio = 1.35_f32;

    let mut dirs: Vec<Dir> = Vec::with_capacity(6);
    let mut anchor_x = points_flat[0];
    let mut anchor_y = points_flat[1];

    let mut i = 2;
    while i + 1 < points_flat.len() {
        let x = points_flat[i];
        let y = points_flat[i + 1];
        i += 2;
        if !x.is_finite() || !y.is_finite() {
            return String::new();
        }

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
                // Reject overly long / noisy strokes instead of truncating into DRDR
                return String::new();
            }
        }
    }

    if is_clockwise_circle(&dirs, points_flat) {
        return "CIRCLE".to_string();
    }

    dirs.into_iter().map(Dir::ch).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_l_shape_close_tab() {
        let map = default_gesture_map();
        let pts = [100.0, 100.0, 102.0, 160.0, 103.0, 220.0, 160.0, 222.0, 230.0, 220.0];
        let res = recognize_gesture(&pts, 1.0, &map);
        assert_eq!(res.pattern, "DR");
        assert_eq!(res.action, GestureAction::CloseTab);
    }

    #[test]
    fn test_u_shape_restore_and_stair_close_all() {
        let map = default_gesture_map();
        // D -> R -> U
        let u_shape = [100.0, 100.0, 100.0, 180.0, 180.0, 180.0, 180.0, 100.0];
        let res = recognize_gesture(&u_shape, 1.0, &map);
        assert_eq!(res.pattern, "DRU");
        assert_eq!(res.action, GestureAction::RestoreClosedTab);

        // D -> R -> D -> R
        let stair = [
            50.0, 50.0,
            50.0, 110.0,
            110.0, 110.0,
            110.0, 170.0,
            170.0, 170.0,
        ];
        let res2 = recognize_gesture(&stair, 1.0, &map);
        assert_eq!(res2.pattern, "DRDR");
        assert_eq!(res2.action, GestureAction::CloseAllTabs);
    }

    #[test]
    fn test_reverse_l_go_back_and_swipe_tabs() {
        let map = default_gesture_map();
        let ur = [100.0, 200.0, 100.0, 120.0, 180.0, 120.0];
        assert_eq!(recognize_gesture(&ur, 1.0, &map).action, GestureAction::GoBack);

        let left = [200.0, 100.0, 120.0, 102.0];
        assert_eq!(recognize_gesture(&left, 1.0, &map).action, GestureAction::NextTab);

        let right = [100.0, 100.0, 180.0, 102.0];
        assert_eq!(recognize_gesture(&right, 1.0, &map).action, GestureAction::PrevTab);
    }

    #[test]
    fn test_clockwise_circle_reload() {
        let map = default_gesture_map();
        // R -> D -> L -> U
        let circle = [
            100.0, 100.0,
            160.0, 100.0,
            160.0, 160.0,
            100.0, 160.0,
            100.0, 105.0,
        ];
        let res = recognize_gesture(&circle, 1.0, &map);
        assert_eq!(res.pattern, "CIRCLE");
        assert_eq!(res.action, GestureAction::Reload);
    }

    #[test]
    fn test_overlong_and_open_circle_rejected() {
        let map = default_gesture_map();
        // DRDRU (>4 directions) must NOT trigger CloseAllTabs
        let overlong = [
            50.0, 50.0,
            50.0, 110.0,
            110.0, 110.0,
            110.0, 170.0,
            170.0, 170.0,
            170.0, 110.0,
        ];
        let res = recognize_gesture(&overlong, 1.0, &map);
        assert_eq!(res.pattern, "");
        assert_eq!(res.action, GestureAction::None);

        // Open clockwise arc where end is far from start
        let open_arc = [
            100.0, 100.0,
            200.0, 100.0,
            200.0, 200.0,
            100.0, 200.0,
            100.0, 400.0,
        ];
        let res2 = recognize_gesture(&open_arc, 1.0, &map);
        assert_ne!(res2.pattern, "CIRCLE");
    }

    #[test]
    fn test_s_shape_focus_search() {
        let map = default_gesture_map();
        // Zigzag S (7 o'clock -> 4 o'clock -> 7 o'clock)
        let zigzag_s = [
            150.0, 100.0,
            115.0, 130.0,
            165.0, 165.0,
            115.0, 200.0,
        ];
        let res = recognize_gesture(&zigzag_s, 1.0, &map);
        assert_eq!(res.pattern, "S");
        assert_eq!(res.action, GestureAction::FocusSearch);

        // Smooth curved S
        let smooth_s = [
            150.0, 100.0,
            125.0, 115.0,
            120.0, 135.0,
            150.0, 155.0,
            160.0, 175.0,
            135.0, 195.0,
            110.0, 210.0,
        ];
        let res2 = recognize_gesture(&smooth_s, 1.0, &map);
        assert_eq!(res2.pattern, "S");
        assert_eq!(res2.action, GestureAction::FocusSearch);

        // Normal vertical scroll must NOT match S
        let scroll = [150.0, 100.0, 152.0, 160.0, 149.0, 220.0, 151.0, 280.0];
        assert_ne!(recognize_gesture(&scroll, 1.0, &map).pattern, "S");

        // Tall vertical scroll with slight horizontal wobble (H-1 regression) must NOT match S
        let tall_wobble = [100.0, 0.0, 80.0, 100.0, 120.0, 200.0, 100.0, 300.0];
        assert_ne!(recognize_gesture(&tall_wobble, 1.0, &map).pattern, "S");
    }

    #[test]
    fn test_jitter_ignored() {
        let map = default_gesture_map();
        let pts = [100.0, 100.0, 104.0, 103.0, 99.0, 102.0];
        let res = recognize_gesture(&pts, 1.0, &map);
        assert_eq!(res.pattern, "");
        assert_eq!(res.action, GestureAction::None);
    }
}
