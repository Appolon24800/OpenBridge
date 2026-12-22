//! What the tests of this crate share.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::{Duration, Instant};

use crate::messages::{deflate, Body};

/// A folder that is removed with the test.
pub struct TempDir(PathBuf);

impl TempDir {
    pub fn new() -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let name = format!("openbridge-health-{}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed));
        let path = std::env::temp_dir().join(name);
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }
}

impl std::ops::Deref for TempDir {
    type Target = Path;
    fn deref(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

pub fn wait_for(what: &str, mut done: impl FnMut() -> bool) {
    let limit = Instant::now() + Duration::from_secs(10);
    while !done() {
        assert!(Instant::now() < limit, "timed out: {what}");
        std::thread::sleep(Duration::from_millis(2));
    }
}

/// The names of the files of a folder, sorted.
pub fn files(dir: &Path) -> Vec<String> {
    let mut names: Vec<String> = std::fs::read_dir(dir)
        .map(|entries| entries.map(|e| e.unwrap().file_name().into_string().unwrap()).collect())
        .unwrap_or_default();
    names.sort();
    names
}

/// The text of a chunk as the watch builds it. `tables` holds a data type and the JSON array of its rows.
pub fn chunk_text(last_sync_time: i64, last: bool, tables: &[(&str, &str)]) -> String {
    let mut text = format!(
        r#"[{{"message_info":[{{"action":"SYNC_DATA"}}]}},{{"device_info":[{{"device":"SM-R960","device_type":10059,"version":4.51,"last_sync_time":{last_sync_time},"start_time":0,"end_time":{last_sync_time},"is_last_chunk":{last}}}]}}"#
    );
    for (name, rows) in tables {
        text += &format!(r#",{{"{name}":{rows}}}"#);
    }
    text + "]"
}

pub fn chunk(last_sync_time: i64, last: bool, tables: &[(&str, &str)]) -> Body {
    Body::parse(&chunk_text(last_sync_time, last, tables)).unwrap()
}

/// One or two rows of each table, with the columns and the order of the watch's first chunk
/// (docs/health/samsung-health-sync.md, section 4). The values are invented.
pub fn watch_rows() -> Body {
    let heart_rate = deflate(
        r#"[{"heart_rate":65.0,"start_time":240000},{"heart_rate":66.0,"start_time":180000},{"heart_rate":70.0,"start_time":120000}]"#,
    );
    let hrv = deflate(r#"[{"start_time":60000,"sdnn":50.5,"rmssd":42.25},{"start_time":30000,"sdnn":51.5,"rmssd":40.125}]"#);
    let spo2 =
        deflate(r#"[{"spo2":97,"start_time":600000,"isIrregular":0},{"spo2":98,"start_time":1800000},{"spo2":0,"start_time":1200000}]"#);
    let respiration = deflate(
        r#"[{"start_time":60000,"respiratory_rate":0.0},{"start_time":120000,"respiratory_rate":13.5},{"start_time":180000,"respiratory_rate":14.0}]"#,
    );
    let skin = deflate(r#"[{"start_time":120000,"mean":34.75},{"start_time":60000,"mean":34.5}]"#);
    let live =
        deflate(r#"[{"heart_rate":96.0,"start_time":7000},{"heart_rate":97.0,"start_time":5000},{"heart_rate":0.0,"start_time":8000}]"#);
    let night = r#""update_time":9,"start_time":0,"time_offset":3600000,"end_time":3600000"#;
    chunk(
        1_800_000_000_000,
        true,
        &[
            (
                "com.samsung.shealth.tracker.pedometer_step_count",
                r#"[{"datauuid":"steps","update_time":1700000000001,"start_time":60000,"time_offset":3600000,"end_time":120000,"count":22,"distance":15.25,"calorie":1},{"datauuid":"idle","update_time":2,"start_time":120000,"time_offset":3600000,"end_time":180000,"count":0,"distance":0.0,"calorie":0}]"#,
            ),
            (
                "com.samsung.shealth.tracker.heart_rate",
                &format!(
                    r#"[{{"datauuid":"rate","update_time":3,"start_time":0,"time_offset":3600000,"end_time":3599999,"heart_rate":67,"binning_data":"{heart_rate}"}},{{"datauuid":"plain rate","update_time":4,"start_time":5000,"end_time":6000,"heart_rate":88}}]"#
                ),
            ),
            (
                "com.samsung.health.hrv",
                &format!(r#"[{{"datauuid":"hrv",{night},"binning_data":"{hrv}"}}]"#),
            ),
            (
                "com.samsung.shealth.tracker.oxygen_saturation",
                &format!(r#"[{{"datauuid":"spo2",{night},"spo2":96,"binning":"{spo2}"}}]"#),
            ),
            (
                "com.samsung.health.respiratory_rate",
                &format!(r#"[{{"datauuid":"respiration",{night},"average":13.6,"binning_data":"{respiration}"}}]"#),
            ),
            (
                "com.samsung.health.skin_temperature",
                &format!(r#"[{{"datauuid":"skin",{night},"temperature":35,"binning_data":"{skin}"}}]"#),
            ),
            (
                "com.samsung.shealth.sleep",
                &format!(r#"[{{"datauuid":"sleep",{night},"has_sleep_data":-1}}]"#),
            ),
            (
                "com.samsung.shealth.exercise",
                &format!(r#"[{{"datauuid":"workout",{night},"calorie":110.5,"exercise_type":11007,"live_data":"{live}"}}]"#),
            ),
            (
                "com.samsung.health.floors_climbed",
                &format!(r#"[{{"datauuid":"floors",{night},"floor":1}}]"#),
            ),
            (
                "com.samsung.health.weight",
                r#"[{"datauuid":"weight","update_time":5,"start_time":1000,"time_offset":7200000,"weight":70.5,"body_fat":20.25,"basal_metabolic_rate":1500}]"#,
            ),
            (
                "com.samsung.health.height",
                r#"[{"datauuid":"height","update_time":6,"start_time":1000,"time_offset":7200000,"height":175.5}]"#,
            ),
            ("com.samsung.shealth.stress", r#"[{"datauuid":"stress","score":91}]"#),
            ("com.samsung.health.device_profile", "[]"),
            (
                "deleted_data",
                r#"[{"data_type":"com.samsung.shealth.sleep","datauuid":"gone","delete_time":7,"flag":1}]"#,
            ),
        ],
    )
}
