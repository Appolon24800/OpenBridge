//! The rows of the watch as records of Health Connect, in the form docs/rust/contracts.md gives them.
//!
//! The limits and numbers are those of `androidx.health.connect:connect-client:1.1.0`, read in its
//! classes.

use serde::Serialize;

use crate::rows::{Entry, Reading, Sample};

pub const STEPS: &str = "StepsRecord";
pub const DISTANCE: &str = "DistanceRecord";
pub const ACTIVE_CALORIES: &str = "ActiveCaloriesBurnedRecord";
pub const HEART_RATE: &str = "HeartRateRecord";
pub const HEART_RATE_VARIABILITY: &str = "HeartRateVariabilityRmssdRecord";
pub const OXYGEN_SATURATION: &str = "OxygenSaturationRecord";
pub const RESPIRATORY_RATE: &str = "RespiratoryRateRecord";
pub const SLEEP: &str = "SleepSessionRecord";
pub const EXERCISE: &str = "ExerciseSessionRecord";
pub const FLOORS: &str = "FloorsClimbedRecord";
pub const WEIGHT: &str = "WeightRecord";
pub const HEIGHT: &str = "HeightRecord";
pub const BODY_FAT: &str = "BodyFatRecord";
pub const BASAL_RATE: &str = "BasalMetabolicRateRecord";
pub const SKIN_TEMPERATURE: &str = "SkinTemperatureRecord";

/// How far ahead of this phone the watch's clock may run.
const CLOCK_SKEW: i64 = 5 * 60_000;
/// A zone offset lies within 18 hours of UTC (`java.time.ZoneOffset`).
const MAX_OFFSET: i64 = 18 * 3600;
/// `SleepSessionRecord.STAGE_TYPE_UNKNOWN`: the watch sends no stages.
const STAGE_UNKNOWN: i32 = 0;

/// One record. Times are in epoch milliseconds, the offset in seconds.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Record {
    /// The class name in Health Connect.
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub start: i64,
    /// `None` for an instant.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end: Option<i64>,
    pub offset: i32,
    /// The model of the watch.
    pub device: String,
    #[serde(flatten)]
    pub value: Value,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(untagged, rename_all_fields = "camelCase")]
pub enum Value {
    Count { count: i64 },
    Meters { meters: f64 },
    Kilocalories { kilocalories: f64 },
    Beats { samples: Vec<Beat> },
    Number { value: f64 },
    Stages { stages: Vec<Stage> },
    Exercise { exercise_type: i32 },
    Floors { floors: f64 },
    Kilograms { kilograms: f64 },
    Percent { percent: f64 },
    BasalRate { kilocalories_per_day: f64 },
    Deltas { baseline: f64, deltas: Vec<Delta> },
}

/// A heart rate in beats per minute.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Beat {
    pub time: i64,
    pub value: i64,
}

/// A temperature in degrees Celsius relative to the baseline.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Delta {
    pub time: i64,
    pub value: f64,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Stage {
    pub start: i64,
    pub end: i64,
    pub stage: i32,
}

/// What a row does not say about its records.
#[derive(Clone, Debug)]
pub struct Context {
    pub now: i64,
    /// This phone's Health Connect takes skin temperature (Android 16 QPR2 and later).
    pub skin_temperature: bool,
    /// The model of the watch.
    pub device: String,
    /// The zone offset of this phone in seconds, for a row that has none.
    pub offset: i32,
}

/// The records of one row, and how many are not offered to Health Connect.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Built {
    pub records: Vec<Record>,
    /// Samples of a type this phone's Health Connect does not have.
    pub unsupported: usize,
    /// Records with a value or a time Health Connect refuses.
    pub refused: usize,
}

/// The records of one row. A bin that is still running ends now.
pub fn build(entry: &Entry, context: &Context) -> Built {
    let offset = entry.offset.map(|ms| ms / 1000).filter(|s| s.abs() <= MAX_OFFSET);
    let mut to = Builder {
        built: Built::default(),
        now: context.now,
        offset: offset.map_or(context.offset, |s| s as i32),
        device: &context.device,
    };
    match &entry.reading {
        Reading::Steps {
            start,
            end,
            count,
            meters,
            kilocalories,
        } => {
            if *count > 0 {
                to.interval(STEPS, *start, *end, Value::Count { count: *count });
            }
            if let Some(meters) = *meters {
                to.interval(DISTANCE, *start, *end, Value::Meters { meters });
            }
            if let Some(kilocalories) = *kilocalories {
                to.interval(ACTIVE_CALORIES, *start, *end, Value::Kilocalories { kilocalories });
            }
        }
        Reading::HeartRate(samples) => to.heart_rate(samples),
        Reading::HeartRateVariability(samples) => {
            // The watch measures values outside the range Health Connect takes. They are no fault of a row.
            for s in samples.iter().filter(|s| (1.0..=200.0).contains(&s.value)) {
                to.instant(HEART_RATE_VARIABILITY, s.time, Value::Number { value: s.value });
            }
        }
        Reading::OxygenSaturation(samples) => {
            for s in samples {
                to.instant(OXYGEN_SATURATION, s.time, Value::Percent { percent: s.value });
            }
        }
        Reading::RespiratoryRate(samples) => {
            for s in samples {
                to.instant(RESPIRATORY_RATE, s.time, Value::Number { value: s.value });
            }
        }
        Reading::SkinTemperature { samples, .. } if !context.skin_temperature => to.built.unsupported += samples.len(),
        Reading::SkinTemperature { start, end, mean, samples } => {
            // The watch sends no baseline. The mean of the night is what its samples are relative to.
            let deltas: Vec<Delta> = samples
                .iter()
                .filter(|s| s.time >= *start && s.time < context.now)
                .map(|s| Delta {
                    time: s.time,
                    value: s.value - mean,
                })
                .collect();
            // Every sample must be strictly before the end of the record, and the last bin of a night
            // starts when the night ends. So the record ends a millisecond after its last sample.
            let end = to.end(*start, *end).max(deltas.last().map_or(0, |d| d.time + 1));
            to.add(SKIN_TEMPERATURE, *start, Some(end), Value::Deltas { baseline: *mean, deltas });
        }
        Reading::Sleep { start, end } => {
            let stages = vec![Stage {
                start: *start,
                end: to.end(*start, *end),
                stage: STAGE_UNKNOWN,
            }];
            to.interval(SLEEP, *start, *end, Value::Stages { stages });
        }
        Reading::Workout {
            start,
            end,
            kind,
            kilocalories,
            heart_rate,
        } => {
            to.interval(
                EXERCISE,
                *start,
                *end,
                Value::Exercise {
                    exercise_type: exercise_type(*kind),
                },
            );
            if let Some(kilocalories) = *kilocalories {
                to.interval(ACTIVE_CALORIES, *start, *end, Value::Kilocalories { kilocalories });
            }
            to.heart_rate(heart_rate);
        }
        Reading::Floors { start, end, floors } => {
            if start < end {
                to.interval(FLOORS, *start, *end, Value::Floors { floors: *floors });
            }
        }
        Reading::Weight {
            time,
            kilograms,
            body_fat,
            basal_rate,
        } => {
            to.instant(WEIGHT, *time, Value::Kilograms { kilograms: *kilograms });
            if let Some(percent) = *body_fat {
                to.instant(BODY_FAT, *time, Value::Percent { percent });
            }
            if let Some(kilocalories_per_day) = *basal_rate {
                to.instant(BASAL_RATE, *time, Value::BasalRate { kilocalories_per_day });
            }
        }
        Reading::Height { time, centimeters } => {
            to.instant(
                HEIGHT,
                *time,
                Value::Meters {
                    meters: centimeters / 100.0,
                },
            );
        }
    }
    to.built
}

struct Builder<'a> {
    built: Built,
    now: i64,
    offset: i32,
    device: &'a str,
}

impl Builder<'_> {
    /// The end of an interval: not after now, and after its start.
    fn end(&self, start: i64, end: i64) -> i64 {
        end.min(self.now).max(start + 1)
    }

    fn interval(&mut self, kind: &'static str, start: i64, end: i64, value: Value) {
        self.add(kind, start, Some(self.end(start, end)), value);
    }

    fn instant(&mut self, kind: &'static str, time: i64, value: Value) {
        self.add(kind, time, None, value);
    }

    fn add(&mut self, kind: &'static str, start: i64, end: Option<i64>, value: Value) {
        if accepted(kind, &value) {
            let record = Record {
                kind,
                start,
                end,
                offset: self.offset,
                device: self.device.to_owned(),
                value,
            };
            self.built.records.push(record);
        } else {
            self.built.refused += 1;
        }
    }

    /// One record for the samples of a row, between 1 and 300 beats per minute.
    fn heart_rate(&mut self, samples: &[Sample]) {
        let samples: Vec<Beat> = samples
            .iter()
            .filter(|s| s.time <= self.now + CLOCK_SKEW)
            .map(|s| Beat {
                time: s.time,
                value: s.value as i64,
            })
            .filter(|b| (1..=300).contains(&b.value))
            .collect();
        if let (Some(first), Some(last)) = (samples.first(), samples.last()) {
            let (start, end) = (first.time, last.time.max(first.time + 1));
            self.add(HEART_RATE, start, Some(end), Value::Beats { samples });
        }
    }
}

/// The ranges the constructors of the client check. One value out of range would make Health Connect refuse
/// the whole call it is in.
fn accepted(kind: &str, value: &Value) -> bool {
    match value {
        Value::Count { count } => (1..=1_000_000).contains(count),
        Value::Meters { meters } => (0.0..=if kind == HEIGHT { 3.0 } else { 1_000_000.0 }).contains(meters),
        Value::Kilocalories { kilocalories } => (0.0..=1_000_000.0).contains(kilocalories),
        Value::Number { value } => (0.0..=1_000.0).contains(value),
        Value::Floors { floors } => (0.0..=1_000_000.0).contains(floors),
        Value::Kilograms { kilograms } => (0.0..=1_000.0).contains(kilograms),
        Value::Percent { percent } => (0.0..=100.0).contains(percent),
        Value::BasalRate { kilocalories_per_day } => (0.0..=10_000.0).contains(kilocalories_per_day),
        Value::Deltas { baseline, deltas } => (0.0..=100.0).contains(baseline) && deltas.iter().all(|d| (-30.0..=30.0).contains(&d.value)),
        Value::Beats { .. } | Value::Stages { .. } | Value::Exercise { .. } => true,
    }
}

/// The `ExerciseSessionRecord.EXERCISE_TYPE_*` for the watch's `exercise_type`
/// (docs/health/watch-metrics.md, section 5). One that Health Connect does not have is another workout.
pub fn exercise_type(watch: i64) -> i32 {
    match watch {
        6003 => 2,                                                                   // BADMINTON
        2001 => 4,                                                                   // BASEBALL
        4003 => 5,                                                                   // BASKETBALL
        11007 | 13004 => 8,                                                          // BIKING
        15003 => 9,                                                                  // BIKING_STATIONARY
        7002 => 11,                                                                  // BOXING
        10009 | 10023 => 13,                                                         // CALISTHENICS
        2003 => 14,                                                                  // CRICKET
        8001..=8004 | 12001 => 16,                                                   // DANCING
        15006 => 25,                                                                 // ELLIPTICAL
        4006 => 28,                                                                  // FOOTBALL_AMERICAN
        11008 => 31,                                                                 // FRISBEE_DISC
        3001 => 32,                                                                  // GOLF
        4005 => 35,                                                                  // HANDBALL
        13001 | 13003 | 13005 => 37,                                                 // HIKING
        4001 | 16006 => 38,                                                          // ICE_HOCKEY
        16003 | 16004 => 39,                                                         // ICE_SKATING
        7003 => 44,                                                                  // MARTIAL_ARTS
        14003 | 14007 | 14009 => 46,                                                 // PADDLING
        9001 => 48,                                                                  // PILATES
        6005 => 50,                                                                  // RACQUETBALL
        13002 => 51,                                                                 // ROCK_CLIMBING
        14010 => 53,                                                                 // ROWING
        15004 => 54,                                                                 // ROWING_MACHINE
        4002 => 55,                                                                  // RUGBY
        1002 | 1007 | 1008 | 7001002 | 8001002 | 9001002 => 56,                      // RUNNING
        15005 => 57,                                                                 // RUNNING_TREADMILL
        14004 | 14012 => 58,                                                         // SAILING
        14005 => 59,                                                                 // SCUBA_DIVING
        10028 | 11001 | 11009 => 60,                                                 // SKATING
        16001 | 16002 | 16008 => 61,                                                 // SKIING
        16007 => 62,                                                                 // SNOWBOARDING
        16009 => 63,                                                                 // SNOWSHOEING
        4004 => 64,                                                                  // SOCCER
        2002 => 65,                                                                  // SOFTBALL
        6001 => 66,                                                                  // SQUASH
        1006 => 68,                                                                  // STAIR_CLIMBING
        15001 | 15007 => 69,                                                         // STAIR_CLIMBING_MACHINE
        10004..=10006 | 10012..=10018 | 10020..=10022 | 10024..=10027 | 15002 => 70, // STRENGTH_TRAINING
        10001 => 71,                                                                 // STRETCHING
        9014001 => 73,                                                               // SWIMMING_OPEN_WATER
        14001 => 74,                                                                 // SWIMMING_POOL
        6004 => 75,                                                                  // TABLE_TENNIS
        6002 => 76,                                                                  // TENNIS
        5001 | 5002 => 78,                                                           // VOLLEYBALL
        1001 => 79,                                                                  // WALKING
        10011 | 10019 => 81,                                                         // WEIGHTLIFTING
        9002 => 83,                                                                  // YOGA
        _ => 0,                                                                      // OTHER_WORKOUT
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{rows, testing::watch_rows};

    const NOW: i64 = 1_800_000_000_000;

    fn context() -> Context {
        Context {
            now: NOW,
            skin_temperature: true,
            device: "SM-R960".into(),
            offset: 7200,
        }
    }

    fn entry(reading: Reading) -> Entry {
        Entry {
            uuid: "a".into(),
            update_time: 1,
            offset: Some(3_600_000),
            reading,
        }
    }

    fn built(reading: Reading) -> Built {
        build(&entry(reading), &context())
    }

    fn kinds(built: &Built) -> Vec<&str> {
        built.records.iter().map(|r| r.kind).collect()
    }

    fn at(time: i64, value: f64) -> Sample {
        Sample { time, value }
    }

    #[test]
    fn a_step_bin_gives_steps_distance_and_calories() {
        let steps = Reading::Steps {
            start: 1_000,
            end: 61_000,
            count: 113,
            meters: Some(88.24),
            kilocalories: Some(5.12),
        };
        assert_eq!(
            serde_json::to_string(&built(steps).records).unwrap(),
            concat!(
                r#"[{"type":"StepsRecord","start":1000,"end":61000,"offset":3600,"device":"SM-R960","count":113},"#,
                r#"{"type":"DistanceRecord","start":1000,"end":61000,"offset":3600,"device":"SM-R960","meters":88.24},"#,
                r#"{"type":"ActiveCaloriesBurnedRecord","start":1000,"end":61000,"offset":3600,"device":"SM-R960","kilocalories":5.12}]"#,
            )
        );
        let empty = Reading::Steps {
            start: 10,
            end: 20,
            count: 0,
            meters: None,
            kilocalories: None,
        };
        assert_eq!(built(empty), Built::default());
    }

    #[test]
    fn every_reading_has_the_members_of_the_contract() {
        let json: Vec<serde_json::Value> = rows::entries(&watch_rows())
            .iter()
            .flat_map(|e| build(e, &context()).records)
            .map(|r| serde_json::to_value(r).unwrap())
            .collect();
        let of = |kind: &str| json.iter().find(|r| r["type"] == kind).unwrap_or_else(|| panic!("no {kind}"));
        assert_eq!(of(HEART_RATE)["samples"][0], serde_json::json!({ "time": 120_000, "value": 70 }));
        assert_eq!(of(HEART_RATE_VARIABILITY)["value"], 40.125);
        assert!(of(HEART_RATE_VARIABILITY).get("end").is_none());
        assert_eq!(of(OXYGEN_SATURATION)["percent"], 97.0);
        assert_eq!(of(RESPIRATORY_RATE)["value"], 13.5);
        assert_eq!(
            of(SLEEP)["stages"][0],
            serde_json::json!({ "start": 0, "end": 3_600_000, "stage": 0 })
        );
        assert_eq!(of(EXERCISE)["exerciseType"], 8);
        assert_eq!(of(FLOORS)["floors"], 1.0);
        assert_eq!(of(WEIGHT)["kilograms"], 70.5);
        assert_eq!(of(BODY_FAT)["percent"], 20.25);
        assert_eq!(of(BASAL_RATE)["kilocaloriesPerDay"], 1500.0);
        assert_eq!(of(HEIGHT)["meters"], 1.755);
        assert_eq!(of(SKIN_TEMPERATURE)["baseline"], 35.0);
        assert_eq!(
            of(SKIN_TEMPERATURE)["deltas"][0],
            serde_json::json!({ "time": 60_000, "value": -0.5 })
        );
        assert_eq!(of(STEPS)["count"], 22);
        assert_eq!(of(DISTANCE)["meters"], 15.25);
        assert_eq!(of(ACTIVE_CALORIES)["kilocalories"], 1.0);
    }

    #[test]
    fn a_bin_still_running_ends_now() {
        let steps = |start, end| Reading::Steps {
            start,
            end,
            count: 5,
            meters: None,
            kilocalories: None,
        };
        assert_eq!(built(steps(NOW - 10_000, NOW + 50_000)).records[0].end, Some(NOW));
        // An interval is never empty.
        assert_eq!(built(steps(NOW, NOW + 50_000)).records[0].end, Some(NOW + 1));
        assert_eq!(built(steps(7, 7)).records[0].end, Some(8));
    }

    #[test]
    fn skin_temperature_ends_after_its_last_sample() {
        let night = || Reading::SkinTemperature {
            start: 0,
            end: 9_000,
            mean: 35.0,
            samples: vec![at(5_000, 34.5), at(9_000, 35.75)],
        };
        let record = built(night()).records.remove(0);
        assert_eq!((record.start, record.end), (0, Some(9_001)));
        let deltas = vec![Delta { time: 5_000, value: -0.5 }, Delta { time: 9_000, value: 0.75 }];
        assert_eq!(record.value, Value::Deltas { baseline: 35.0, deltas });

        // Where the phone has no such record, nothing is offered and the samples are counted.
        let elsewhere = build(
            &entry(night()),
            &Context {
                skin_temperature: false,
                ..context()
            },
        );
        assert_eq!(
            elsewhere,
            Built {
                unsupported: 2,
                ..Default::default()
            }
        );
    }

    #[test]
    fn samples_outside_the_range_of_health_connect_are_left_out() {
        let hrv = built(Reading::HeartRateVariability(vec![at(1, 85.2), at(2, 250.0), at(3, 0.5)]));
        assert_eq!((hrv.records.len(), hrv.refused), (1, 0));

        // A heart rate up to five minutes ahead of this phone. A record of one sample lasts a millisecond.
        let rate = built(Reading::HeartRate(vec![
            at(NOW + 60_000, 70.9),
            at(NOW + 60_001, 0.4),
            at(NOW + 600_000, 75.0),
        ]));
        let record = &rate.records[0];
        assert_eq!((record.start, record.end), (NOW + 60_000, Some(NOW + 60_001)));
        assert_eq!(
            record.value,
            Value::Beats {
                samples: vec![Beat {
                    time: NOW + 60_000,
                    value: 70
                }]
            }
        );
        assert_eq!(built(Reading::HeartRate(vec![at(1, 301.0)])), Built::default());
    }

    #[test]
    fn a_value_health_connect_refuses_is_counted_and_does_not_stop_the_row() {
        let weight = built(Reading::Weight {
            time: 1,
            kilograms: 1_200.0,
            body_fat: Some(20.0),
            basal_rate: Some(20_000.0),
        });
        assert_eq!((kinds(&weight), weight.refused), (vec![BODY_FAT], 2));
        assert_eq!(
            built(Reading::Height {
                time: 1,
                centimeters: 301.0
            })
            .refused,
            1
        );
    }

    #[test]
    fn a_workout_gives_its_session_its_calories_and_its_heart_rate() {
        let workout = Reading::Workout {
            start: 0,
            end: 9_000,
            kind: 11007,
            kilocalories: Some(110.5),
            heart_rate: vec![at(1_000, 97.0), at(3_000, 96.0)],
        };
        let built = built(workout);
        assert_eq!(kinds(&built), [EXERCISE, ACTIVE_CALORIES, HEART_RATE]);
        assert_eq!((built.records[2].start, built.records[2].end), (1_000, Some(3_000)));
    }

    #[test]
    fn a_row_without_a_valid_offset_takes_that_of_the_phone() {
        for offset in [None, Some(99 * 3_600_000)] {
            let row = Entry {
                offset,
                ..entry(Reading::Height {
                    time: 1,
                    centimeters: 175.0,
                })
            };
            assert_eq!(build(&row, &context()).records[0].offset, 7200);
        }
    }

    #[test]
    fn maps_the_exercises_of_the_watch() {
        let known = [
            (1001, 79),
            (1002, 56),
            (1008, 56),
            (11007, 8),
            (13001, 37),
            (14001, 74),
            (9002, 83),
            (15002, 70),
            (15005, 57),
            (16008, 61),
        ];
        for (watch, health_connect) in known {
            assert_eq!(exercise_type(watch), health_connect, "{watch}");
        }
        for unknown in [0, 99999, 12345] {
            assert_eq!(exercise_type(unknown), 0);
        }
    }
}
