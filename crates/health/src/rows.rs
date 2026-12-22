//! What the rows of the watch's tables mean, as far as OpenBridge writes them.
//!
//! The columns and units were read on real rows on 2026-11-29
//! (status/2026-11-29-health-sync-first-capture.md): epoch milliseconds for every time, meters, kcal,
//! bpm, percent, per minute, degrees Celsius, kilograms and centimeters.

use serde_json::{Map, Value};

use crate::messages::{inflate, integer, number, text, Blob, Body};

type Row = Map<String, Value>;

pub const STEPS: &str = "com.samsung.shealth.tracker.pedometer_step_count";
pub const HEART_RATE: &str = "com.samsung.shealth.tracker.heart_rate";
pub const HEART_RATE_VARIABILITY: &str = "com.samsung.health.hrv";
pub const OXYGEN_SATURATION: &str = "com.samsung.shealth.tracker.oxygen_saturation";
pub const RESPIRATORY_RATE: &str = "com.samsung.health.respiratory_rate";
pub const SKIN_TEMPERATURE: &str = "com.samsung.health.skin_temperature";
pub const SLEEP: &str = "com.samsung.shealth.sleep";
pub const EXERCISE: &str = "com.samsung.shealth.exercise";
pub const FLOORS: &str = "com.samsung.health.floors_climbed";
pub const WEIGHT: &str = "com.samsung.health.weight";
pub const HEIGHT: &str = "com.samsung.health.height";
/// The table of the rows the user deleted on the watch.
const DELETED: &str = "deleted_data";

/// The data types OpenBridge writes.
const WRITTEN: [&str; 11] = [
    STEPS,
    HEART_RATE,
    HEART_RATE_VARIABILITY,
    OXYGEN_SATURATION,
    RESPIRATORY_RATE,
    SKIN_TEMPERATURE,
    SLEEP,
    EXERCISE,
    FLOORS,
    WEIGHT,
    HEIGHT,
];

/// One measurement at a time.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Sample {
    pub time: i64,
    pub value: f64,
}

/// What one row says. Samples are in rising order of time, one per time. A zero is `None`.
#[derive(Clone, Debug, PartialEq)]
pub enum Reading {
    /// The steps of one bin.
    Steps {
        start: i64,
        end: i64,
        count: i64,
        meters: Option<f64>,
        kilocalories: Option<f64>,
    },
    /// Beats per minute, a sample per minute.
    HeartRate(Vec<Sample>),
    /// The RMSSD in milliseconds, a sample every 30 s.
    HeartRateVariability(Vec<Sample>),
    /// Percent, a sample every ten minutes.
    OxygenSaturation(Vec<Sample>),
    /// Breaths per minute.
    RespiratoryRate(Vec<Sample>),
    /// One night in degrees Celsius, a sample per minute, and the mean of the row.
    SkinTemperature {
        start: i64,
        end: i64,
        mean: f64,
        samples: Vec<Sample>,
    },
    /// A night. The watch sends no stages.
    Sleep {
        start: i64,
        end: i64,
    },
    /// A workout. `kind` is the watch's `exercise_type` (docs/health/watch-metrics.md, section 5), and the
    /// heart rate is what `live_data` holds, a sample per second.
    Workout {
        start: i64,
        end: i64,
        kind: i64,
        kilocalories: Option<f64>,
        heart_rate: Vec<Sample>,
    },
    Floors {
        start: i64,
        end: i64,
        floors: f64,
    },
    /// Kilograms, body fat in percent, and the basal metabolic rate in kilocalories a day.
    Weight {
        time: i64,
        kilograms: f64,
        body_fat: Option<f64>,
        basal_rate: Option<f64>,
    },
    Height {
        time: i64,
        centimeters: f64,
    },
}

/// One row OpenBridge writes. The watch sends rows again after a reset: one whose id and `update_time`
/// are known is a duplicate, and one whose `update_time` changed replaces what was written before.
#[derive(Clone, Debug, PartialEq)]
pub struct Entry {
    pub uuid: String,
    pub update_time: i64,
    /// The zone offset in milliseconds, when the row has one.
    pub offset: Option<i64>,
    pub reading: Reading,
}

/// Everything of the chunk that OpenBridge writes, in its order. A row it cannot read is left out.
pub fn entries(body: &Body) -> Vec<Entry> {
    body.tables()
        .flat_map(|(table, rows)| rows.filter_map(move |row| entry(table, row)))
        .collect()
}

/// The ids of the rows the user deleted on the watch.
pub fn deletions(body: &Body) -> Vec<String> {
    body.tables()
        .filter(|(table, _)| *table == DELETED)
        .flat_map(|(_, rows)| rows.filter_map(|row| text(row, "datauuid")).map(str::to_owned))
        .collect()
}

/// The number of rows of the types OpenBridge writes.
pub(crate) fn count(body: &Body) -> usize {
    body.tables()
        .filter(|(table, _)| WRITTEN.contains(table))
        .map(|(_, rows)| rows.count())
        .sum()
}

fn entry(table: &str, row: &Row) -> Option<Entry> {
    Some(Entry {
        uuid: text(row, "datauuid").filter(|id| !id.is_empty())?.to_owned(),
        update_time: integer(row, "update_time").unwrap_or(0),
        offset: integer(row, "time_offset"),
        reading: reading(table, row)?,
    })
}

fn reading(table: &str, row: &Row) -> Option<Reading> {
    Some(match table {
        STEPS => {
            let (start, end) = range(row)?;
            Reading::Steps {
                start,
                end,
                count: integer(row, "count")?,
                meters: positive(row, "distance"),
                kilocalories: positive(row, "calorie"),
            }
        }
        HEART_RATE => {
            let binned = samples(row, "binning_data", "heart_rate", 0.0, f64::MAX);
            Reading::HeartRate(if binned.is_empty() {
                vec![Sample {
                    time: integer(row, "start_time")?,
                    value: positive(row, "heart_rate")?,
                }]
            } else {
                binned
            })
        }
        HEART_RATE_VARIABILITY => Reading::HeartRateVariability(some(samples(row, "binning_data", "rmssd", 0.0, f64::MAX))?),
        OXYGEN_SATURATION => Reading::OxygenSaturation(some(samples(row, "binning", "spo2", 0.0, 100.0))?),
        RESPIRATORY_RATE => Reading::RespiratoryRate(some(samples(row, "binning_data", "respiratory_rate", 0.0, f64::MAX))?),
        SKIN_TEMPERATURE => {
            let (start, end) = range(row)?;
            let samples = some(samples(row, "binning_data", "mean", 20.0, 45.0))?;
            let mean = positive(row, "temperature").unwrap_or_else(|| samples.iter().map(|s| s.value).sum::<f64>() / samples.len() as f64);
            Reading::SkinTemperature { start, end, mean, samples }
        }
        SLEEP => {
            let (start, end) = range(row).filter(|(start, end)| start < end)?;
            Reading::Sleep { start, end }
        }
        EXERCISE => {
            let (start, end) = range(row).filter(|(start, end)| start < end)?;
            Reading::Workout {
                start,
                end,
                kind: integer(row, "exercise_type").unwrap_or(0),
                kilocalories: positive(row, "calorie"),
                heart_rate: samples(row, "live_data", "heart_rate", 0.0, f64::MAX),
            }
        }
        FLOORS => {
            let (start, end) = range(row)?;
            Reading::Floors {
                start,
                end,
                floors: positive(row, "floor")?,
            }
        }
        WEIGHT => Reading::Weight {
            time: integer(row, "start_time")?,
            kilograms: positive(row, "weight")?,
            body_fat: positive(row, "body_fat").filter(|percent| *percent < 100.0),
            basal_rate: positive(row, "basal_metabolic_rate"),
        },
        HEIGHT => Reading::Height {
            time: integer(row, "start_time")?,
            centimeters: positive(row, "height")?,
        },
        _ => return None,
    })
}

/// The samples of a blob column: a JSON array of objects with `start_time` and the measured value, as gzip
/// over Base64. A value outside `above < value <= most` is left out: the watch writes 0 for no measurement.
/// The watch lists its samples newest first.
fn samples(row: &Row, column: &str, measured: &str, above: f64, most: f64) -> Vec<Sample> {
    let Some(wire) = text(row, column) else { return Vec::new() };
    let inflated = match inflate(wire) {
        Blob::Text(text) => text,
        Blob::NotGzip => wire.to_owned(),
        Blob::Broken => return Vec::new(),
    };
    let bins: Vec<Value> = serde_json::from_str(&inflated).unwrap_or_default();
    let mut samples: Vec<Sample> = bins
        .iter()
        .filter_map(Value::as_object)
        .filter_map(|bin| {
            Some(Sample {
                time: integer(bin, "start_time")?,
                value: number(bin, measured)?,
            })
        })
        .filter(|s| s.value > above && s.value <= most)
        .collect();
    samples.sort_by_key(|s| s.time);
    samples.dedup_by_key(|s| s.time);
    samples
}

fn some(samples: Vec<Sample>) -> Option<Vec<Sample>> {
    Some(samples).filter(|s| !s.is_empty())
}

/// The start and end of a row whose end is not before its start.
fn range(row: &Row) -> Option<(i64, i64)> {
    Some((integer(row, "start_time")?, integer(row, "end_time")?)).filter(|(start, end)| start <= end)
}

fn positive(row: &Row, column: &str) -> Option<f64> {
    number(row, column).filter(|n| *n > 0.0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::{chunk, watch_rows};

    fn at(time: i64, value: f64) -> Sample {
        Sample { time, value }
    }

    #[test]
    fn reads_every_written_table_with_its_units() {
        let body = watch_rows();
        assert_eq!(body.tables().count(), 14);
        assert_eq!(count(&body), 13);
        let entries = entries(&body);
        let first = &entries[0];
        assert_eq!((first.uuid.as_str(), first.update_time), ("steps", 1_700_000_000_001));
        assert_eq!(first.offset, Some(3_600_000));
        assert_eq!(entries[3].offset, None);

        let readings: Vec<Reading> = entries.into_iter().map(|e| e.reading).collect();
        assert_eq!(
            readings,
            [
                Reading::Steps {
                    start: 60_000,
                    end: 120_000,
                    count: 22,
                    meters: Some(15.25),
                    kilocalories: Some(1.0)
                },
                Reading::Steps {
                    start: 120_000,
                    end: 180_000,
                    count: 0,
                    meters: None,
                    kilocalories: None
                },
                Reading::HeartRate(vec![at(120_000, 70.0), at(180_000, 66.0), at(240_000, 65.0)]),
                Reading::HeartRate(vec![at(5_000, 88.0)]),
                Reading::HeartRateVariability(vec![at(30_000, 40.125), at(60_000, 42.25)]),
                Reading::OxygenSaturation(vec![at(600_000, 97.0), at(1_800_000, 98.0)]),
                Reading::RespiratoryRate(vec![at(120_000, 13.5), at(180_000, 14.0)]),
                Reading::SkinTemperature {
                    start: 0,
                    end: 3_600_000,
                    mean: 35.0,
                    samples: vec![at(60_000, 34.5), at(120_000, 34.75)],
                },
                Reading::Sleep { start: 0, end: 3_600_000 },
                Reading::Workout {
                    start: 0,
                    end: 3_600_000,
                    kind: 11007,
                    kilocalories: Some(110.5),
                    heart_rate: vec![at(5_000, 97.0), at(7_000, 96.0)],
                },
                Reading::Floors {
                    start: 0,
                    end: 3_600_000,
                    floors: 1.0
                },
                Reading::Weight {
                    time: 1_000,
                    kilograms: 70.5,
                    body_fat: Some(20.25),
                    basal_rate: Some(1500.0)
                },
                Reading::Height {
                    time: 1_000,
                    centimeters: 175.5
                },
            ]
        );
    }

    #[test]
    fn the_deletions() {
        assert_eq!(deletions(&watch_rows()), ["gone"]);
        assert!(deletions(&chunk(1, true, &[(DELETED, r#"[{"data_type":"x"}]"#)])).is_empty());
    }

    #[test]
    fn rows_it_cannot_read_are_left_out() {
        for (table, row) in [
            (STEPS, r#"{"start_time":5,"end_time":6,"count":3}"#),
            (STEPS, r#"{"datauuid":"a","start_time":9,"end_time":6,"count":3}"#),
            (STEPS, r#"{"datauuid":"a","start_time":6,"end_time":9}"#),
            (SLEEP, r#"{"datauuid":"a","start_time":6,"end_time":6}"#),
            (HEART_RATE, r#"{"datauuid":"a","start_time":6,"end_time":9,"heart_rate":0}"#),
            (HEART_RATE, r#"{"datauuid":"","start_time":6,"heart_rate":70}"#),
            (HEART_RATE_VARIABILITY, r#"{"datauuid":"a","binning_data":"H4sIAAAAAAAC/4uu"}"#),
            ("unknown.table", r#"{"datauuid":"a","start_time":6,"end_time":9}"#),
        ] {
            assert_eq!(entries(&chunk(1, true, &[(table, &format!("[{row}]"))])), [], "{row}");
        }
    }

    #[test]
    fn a_skin_temperature_without_a_mean_takes_that_of_its_samples() {
        // The blob may come as plain JSON: the watch inflates it when the phone does not ask for gzip.
        let row = r#"[{"datauuid":"a","start_time":1,"end_time":9,"binning_data":"[{\"start_time\":2,\"mean\":34},{\"start_time\":3,\"mean\":36},{\"start_time\":4,\"mean\":3}]"}]"#;
        let read = entries(&chunk(1, true, &[(SKIN_TEMPERATURE, row)])).remove(0).reading;
        assert_eq!(
            read,
            Reading::SkinTemperature {
                start: 1,
                end: 9,
                mean: 35.0,
                samples: vec![at(2, 34.0), at(3, 36.0)]
            }
        );
    }
}
