//! Google's `DataBundle`, the bytes of a `DataMap`: the payload of most data items, and the "protogen"
//! settings of the time and battery messages.

use openbridge_transport::proto::{DataBundle, Field, TypedValue, Value, ValueType};
use prost::Message;

/// Collects the fields of a [`DataBundle`] in the order of the calls. `None` adds nothing, so optional
/// keys stay absent, as the stock phone leaves them.
#[derive(Default)]
pub struct Writer(DataBundle);

fn typed(kind: ValueType, value: Value) -> TypedValue {
    TypedValue {
        r#type: Some(kind as i32),
        value: Some(value),
    }
}

impl Writer {
    pub fn new() -> Self {
        Self::default()
    }

    fn add(mut self, key: &str, kind: ValueType, value: Option<Value>) -> Self {
        if let Some(value) = value {
            self.0.field.push(Field {
                name: Some(key.into()),
                typed_value: Some(Box::new(typed(kind, value))),
            });
        }
        self
    }

    pub fn string<'a>(self, key: &str, value: impl Into<Option<&'a str>>) -> Self {
        let value = value.into().map(|v| Value {
            value_string: Some(v.into()),
            ..Default::default()
        });
        self.add(key, ValueType::String, value)
    }
    pub fn long(self, key: &str, value: impl Into<Option<i64>>) -> Self {
        let value = value.into().map(|v| Value {
            value_long: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::Long, value)
    }
    pub fn int(self, key: &str, value: impl Into<Option<i32>>) -> Self {
        let value = value.into().map(|v| Value {
            value_int: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::Int, value)
    }
    pub fn float(self, key: &str, value: impl Into<Option<f32>>) -> Self {
        let value = value.into().map(|v| Value {
            value_float: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::Float, value)
    }
    pub fn double(self, key: &str, value: impl Into<Option<f64>>) -> Self {
        let value = value.into().map(|v| Value {
            value_double: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::Double, value)
    }
    pub fn boolean(self, key: &str, value: impl Into<Option<bool>>) -> Self {
        let value = value.into().map(|v| Value {
            value_boolean: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::Boolean, value)
    }
    pub fn bytes(self, key: &str, value: impl Into<Option<Vec<u8>>>) -> Self {
        let value = value.into().map(|v| Value {
            value_byte_array: Some(v),
            ..Default::default()
        });
        self.add(key, ValueType::ByteArray, value)
    }
    pub fn strings(self, key: &str, value: impl Into<Option<Vec<String>>>) -> Self {
        let value = value.into().map(|v| Value {
            value_string_array: v,
            ..Default::default()
        });
        self.add(key, ValueType::StringArray, value)
    }
    pub fn longs(self, key: &str, value: impl Into<Option<Vec<i64>>>) -> Self {
        let value = value.into().map(|v| Value {
            value_long_array: v,
            ..Default::default()
        });
        self.add(key, ValueType::LongArray, value)
    }
    /// A reference to the asset at this index of the item's asset list.
    pub fn asset(self, key: &str, index: impl Into<Option<usize>>) -> Self {
        let value = index.into().map(|v| Value {
            value_asset_index: Some(v as i64),
            ..Default::default()
        });
        self.add(key, ValueType::AssetIndex, value)
    }
    pub fn bundle(self, key: &str, value: impl Into<Option<DataBundle>>) -> Self {
        let value = value.into().map(|v| Value {
            value_data_bundle: v.field,
            ..Default::default()
        });
        self.add(key, ValueType::DataBundle, value)
    }
    /// An `ArrayList<DataMap>`. An empty list is a field without elements, which the stock phone sends.
    pub fn bundles(self, key: &str, value: Vec<DataBundle>) -> Self {
        let list = value
            .into_iter()
            .map(|b| {
                typed(
                    ValueType::DataBundle,
                    Value {
                        value_data_bundle: b.field,
                        ..Default::default()
                    },
                )
            })
            .collect();
        self.add(
            key,
            ValueType::ArrayList,
            Some(Value {
                value_array_list: list,
                ..Default::default()
            }),
        )
    }

    pub fn build(self) -> DataBundle {
        self.0
    }
    pub fn encode(self) -> Vec<u8> {
        self.0.encode_to_vec()
    }
}

/// Reads the fields of a [`DataBundle`]. An absent key is `None`.
pub trait Read {
    fn value(&self, key: &str) -> Option<&TypedValue>;

    fn string(&self, key: &str) -> Option<&str> {
        self.value(key)?.value.as_ref()?.value_string.as_deref()
    }
    fn long(&self, key: &str) -> Option<i64> {
        self.value(key)?.value.as_ref()?.value_long
    }
    fn int(&self, key: &str) -> Option<i32> {
        self.value(key)?.value.as_ref()?.value_int
    }
    fn float(&self, key: &str) -> Option<f32> {
        self.value(key)?.value.as_ref()?.value_float
    }
    fn boolean(&self, key: &str) -> Option<bool> {
        self.value(key)?.value.as_ref()?.value_boolean
    }
    fn strings(&self, key: &str) -> Option<&[String]> {
        Some(&self.value(key)?.value.as_ref()?.value_string_array)
    }
    fn longs(&self, key: &str) -> Option<&[i64]> {
        Some(&self.value(key)?.value.as_ref()?.value_long_array)
    }
    fn asset(&self, key: &str) -> Option<usize> {
        let typed = self.value(key).filter(|v| v.r#type == Some(ValueType::AssetIndex as i32))?;
        typed.value.as_ref()?.value_asset_index.map(|i| i as usize)
    }
    fn bundle(&self, key: &str) -> Option<DataBundle> {
        Some(DataBundle {
            field: self.value(key)?.value.as_ref()?.value_data_bundle.clone(),
        })
    }
    fn bundles(&self, key: &str) -> Option<Vec<DataBundle>> {
        let list = &self.value(key)?.value.as_ref()?.value_array_list;
        let fields = |v: &TypedValue| v.value.as_ref().map(|v| v.value_data_bundle.clone()).unwrap_or_default();
        Some(list.iter().map(|v| DataBundle { field: fields(v) }).collect())
    }
}

impl Read for DataBundle {
    fn value(&self, key: &str) -> Option<&TypedValue> {
        self.field.iter().find(|f| f.name.as_deref() == Some(key))?.typed_value.as_deref()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::hex;

    /// Bodies of the stock capture of 2026-11-27: the S21's `dynamic_ringer/enabled`, and the watch's
    /// `bridge_mode`, `NotificationTimeTracker/android` and `c_alarm/noti_map`.
    #[test]
    fn the_bytes_are_those_of_the_stock_bodies() {
        assert_eq!(
            hex(&Writer::new().boolean("enabled", false).encode()),
            "0a110a07656e61626c65641206080812024000"
        );
        assert_eq!(
            hex(&Writer::new().int("bridge_mode", 1).encode()),
            "0a150a0b6272696467655f6d6f64651206080612023001"
        );
        assert_eq!(
            hex(&Writer::new().int("notification_frequency", 1).long("t", 1_795_786_425_387).encode()),
            "0a200a166e6f74696669636174696f6e5f6672657175656e637912060806120230010a100a0174120b0805120728ab88d9e9a134"
        );
        assert_eq!(
            hex(&Writer::new().string("noti_data", r#"{"noti_map":{"73be8fe4":true}}"#).encode()),
            "0a310a096e6f74695f64617461122408021220121e7b226e6f74695f6d6170223a7b223733626538666534223a747275657d7d"
        );
    }

    #[test]
    fn every_type_the_watch_reads_comes_back() {
        let bytes = Writer::new()
            .string("title_raw", "Hi\nthere ü")
            .int("color", -0x10000)
            .long("when", -5)
            .boolean("show_when", true)
            .float("progress", 0.5)
            .strings("inbox_lines", vec!["a".into(), "b".into()])
            .longs("vibrate", vec![0, 250])
            .bytes("blob", vec![1, 2, 3])
            .asset("icon", 2)
            .bundle("inner", Writer::new().string("k", "v").build())
            .bundles("actions", vec![Writer::new().string("title_html", "Reply").build()])
            .bundles("wearable_actions", vec![])
            .encode();
        let b = DataBundle::decode(&bytes[..]).unwrap();
        assert_eq!(b.string("title_raw"), Some("Hi\nthere ü"));
        assert_eq!(b.int("color"), Some(-0x10000));
        assert_eq!(b.long("when"), Some(-5));
        assert_eq!(b.boolean("show_when"), Some(true));
        assert_eq!(b.float("progress"), Some(0.5));
        assert_eq!(b.strings("inbox_lines").unwrap(), ["a", "b"]);
        assert_eq!(b.longs("vibrate").unwrap(), [0, 250]);
        assert_eq!(
            b.value("blob").unwrap().value.as_ref().unwrap().value_byte_array,
            Some(vec![1, 2, 3])
        );
        assert_eq!(b.asset("icon"), Some(2));
        assert_eq!(b.asset("color"), None, "a number is no asset reference");
        assert_eq!(b.bundle("inner").unwrap().string("k"), Some("v"));
        assert_eq!(b.bundles("actions").unwrap()[0].string("title_html"), Some("Reply"));
        assert_eq!(b.bundles("wearable_actions"), Some(vec![]), "an empty list is not an absent one");
        assert_eq!(b.string("absent"), None);
        assert_eq!(b.bundles("absent"), None);
    }

    #[test]
    fn an_absent_value_adds_no_field() {
        assert!(Writer::new()
            .string("a", None)
            .int("b", None)
            .boolean("c", None)
            .build()
            .field
            .is_empty());
    }
}
