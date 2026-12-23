//! Messages of the Wear OS data layer.
//!
//! The field numbers are those of `docs/protocol/wearable.proto` and `docs/protocol/databundle.proto`,
//! which name the source of each. A field that a stock peer requires is `Option` here too: the writer
//! decides, and an absent field differs from an empty one on the wire.

#![allow(missing_docs)]

#[derive(Clone, PartialEq, prost::Message)]
pub struct AckAsset {
    #[prost(string, optional, tag = "1")]
    pub digest: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, prost::Enumeration)]
#[repr(i32)]
pub enum Operation {
    GetAccounts = 1,
    AccountsResponse = 2,
    RemoveAccounts = 3,
    RemoveAccountsConfirm = 4,
    Cancel = 5,
    Error = 6,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct AccountMatch {
    #[prost(enumeration = "Operation", optional, tag = "1")]
    pub operation: Option<i32>,
    #[prost(message, repeated, tag = "2")]
    pub accounts: Vec<WatchAccount>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct WatchAccount {
    #[prost(string, optional, tag = "2")]
    pub name: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ControlMessage {
    #[prost(int32, optional, tag = "1")]
    pub r#type: Option<i32>,
    #[prost(message, optional, tag = "2")]
    pub account_match: Option<AccountMatch>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct AppKey {
    #[prost(string, optional, tag = "1")]
    pub package_name: Option<String>,
    #[prost(string, optional, tag = "2")]
    pub signature_digest: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct AppKeys {
    #[prost(message, repeated, tag = "1")]
    pub app_keys: Vec<AppKey>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Asset {
    #[prost(string, optional, tag = "4")]
    pub digest: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct AssetEntry {
    #[prost(string, optional, tag = "1")]
    pub key: Option<String>,
    #[prost(message, optional, tag = "2")]
    pub value: Option<Asset>,
    #[prost(int32, optional, tag = "3")]
    pub unknown3: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ChannelControlRequest {
    #[prost(int32, optional, tag = "1")]
    pub r#type: Option<i32>,
    #[prost(fixed64, optional, tag = "2")]
    pub channel_id: Option<u64>,
    #[prost(bool, optional, tag = "3")]
    pub from_channel_operator: Option<bool>,
    #[prost(string, optional, tag = "4")]
    pub package_name: Option<String>,
    #[prost(string, optional, tag = "5")]
    pub signature_digest: Option<String>,
    #[prost(string, optional, tag = "6")]
    pub path: Option<String>,
    #[prost(int32, optional, tag = "7")]
    pub close_error_code: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ChannelDataAckRequest {
    #[prost(message, optional, tag = "1")]
    pub header: Option<ChannelDataHeader>,
    #[prost(bool, optional, tag = "2")]
    pub final_message: Option<bool>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ChannelDataHeader {
    #[prost(fixed64, optional, tag = "1")]
    pub channel_id: Option<u64>,
    #[prost(bool, optional, tag = "2")]
    pub from_channel_operator: Option<bool>,
    #[prost(int64, optional, tag = "3")]
    pub request_id: Option<i64>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ChannelDataRequest {
    #[prost(message, optional, tag = "1")]
    pub header: Option<ChannelDataHeader>,
    #[prost(bytes = "vec", optional, tag = "2")]
    pub payload: Option<Vec<u8>>,
    #[prost(bool, optional, tag = "3")]
    pub final_message: Option<bool>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct ChannelRequest {
    #[prost(message, optional, tag = "2")]
    pub channel_control_request: Option<ChannelControlRequest>,
    #[prost(message, optional, tag = "3")]
    pub channel_data_request: Option<ChannelDataRequest>,
    #[prost(message, optional, tag = "4")]
    pub channel_data_ack_request: Option<ChannelDataAckRequest>,
    #[prost(int32, optional, tag = "6")]
    pub version: Option<i32>,
    #[prost(int32, optional, tag = "7")]
    pub origin: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Connect {
    #[prost(string, optional, tag = "1")]
    pub id: Option<String>,
    #[prost(string, optional, tag = "2")]
    pub name: Option<String>,
    #[prost(int64, optional, tag = "3")]
    pub peer_android_id: Option<i64>,
    #[prost(int32, optional, tag = "4")]
    pub unknown4: Option<i32>,
    #[prost(int32, optional, tag = "5")]
    pub peer_version: Option<i32>,
    #[prost(int32, optional, tag = "6")]
    pub peer_minimum_version: Option<i32>,
    #[prost(string, optional, tag = "7")]
    pub network_id: Option<String>,
    #[prost(bool, optional, tag = "9")]
    pub is_migrating: Option<bool>,
    /// The phone a watch leaves: the node id it still knows. In the watch's hello during a transfer.
    #[prost(string, optional, tag = "10")]
    pub migrating_from: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct FetchAsset {
    #[prost(string, optional, tag = "1")]
    pub package_name: Option<String>,
    #[prost(string, optional, tag = "2")]
    pub asset_name: Option<String>,
    #[prost(bool, optional, tag = "3")]
    pub permission: Option<bool>,
    #[prost(string, optional, tag = "4")]
    pub signature_digest: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct FilePiece {
    #[prost(string, optional, tag = "1")]
    pub file_name: Option<String>,
    #[prost(bool, optional, tag = "2")]
    pub final_piece: Option<bool>,
    #[prost(bytes = "vec", optional, tag = "3")]
    pub piece: Option<Vec<u8>>,
    #[prost(string, optional, tag = "4")]
    pub digest: Option<String>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Heartbeat {}

#[derive(Clone, PartialEq, prost::Message)]
pub struct MessagePiece {
    #[prost(bytes = "vec", optional, tag = "1")]
    pub data: Option<Vec<u8>>,
    #[prost(string, optional, tag = "2")]
    pub digest: Option<String>,
    #[prost(int32, optional, tag = "3")]
    pub this_piece: Option<i32>,
    #[prost(int32, optional, tag = "4")]
    pub total_pieces: Option<i32>,
    #[prost(int32, optional, tag = "5")]
    pub queue_id: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Request {
    #[prost(int32, optional, tag = "1")]
    pub request_id: Option<i32>,
    #[prost(string, optional, tag = "2")]
    pub package_name: Option<String>,
    #[prost(string, optional, tag = "3")]
    pub signature_digest: Option<String>,
    #[prost(string, optional, tag = "4")]
    pub target_node_id: Option<String>,
    #[prost(int32, optional, tag = "5")]
    pub unknown5: Option<i32>,
    #[prost(string, optional, tag = "6")]
    pub path: Option<String>,
    #[prost(bytes = "vec", optional, tag = "7")]
    pub raw_data: Option<Vec<u8>>,
    #[prost(string, optional, tag = "8")]
    pub source_node_id: Option<String>,
    #[prost(message, optional, tag = "9")]
    pub request: Option<ChannelRequest>,
    #[prost(int32, optional, tag = "13")]
    pub priority: Option<i32>,
    #[prost(int32, optional, tag = "10")]
    pub generation: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct RootMessage {
    #[prost(message, optional, tag = "4")]
    pub set_asset: Option<SetAsset>,
    #[prost(message, optional, tag = "5")]
    pub ack_asset: Option<AckAsset>,
    #[prost(message, optional, tag = "6")]
    pub fetch_asset: Option<FetchAsset>,
    #[prost(message, optional, tag = "7")]
    pub connect: Option<Connect>,
    #[prost(message, optional, tag = "8")]
    pub sync_start: Option<SyncStart>,
    #[prost(message, optional, tag = "9")]
    pub set_data_item: Option<SetDataItem>,
    #[prost(message, optional, tag = "10")]
    pub rpc_request: Option<Request>,
    #[prost(message, optional, tag = "11")]
    pub heartbeat: Option<Heartbeat>,
    #[prost(message, optional, tag = "12")]
    pub file_piece: Option<FilePiece>,
    #[prost(bool, optional, tag = "13")]
    pub has_asset: Option<bool>,
    #[prost(message, optional, tag = "16")]
    pub channel_request: Option<Request>,
    #[prost(message, optional, tag = "20")]
    pub control_message: Option<ControlMessage>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct SetAsset {
    #[prost(string, optional, tag = "1")]
    pub digest: Option<String>,
    #[prost(bytes = "vec", optional, tag = "2")]
    pub data: Option<Vec<u8>>,
    #[prost(message, optional, tag = "3")]
    pub appkeys: Option<AppKeys>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct SetDataItem {
    #[prost(string, optional, tag = "1")]
    pub package_name: Option<String>,
    #[prost(string, optional, tag = "2")]
    pub uri: Option<String>,
    #[prost(string, repeated, tag = "3")]
    pub unknown3: Vec<String>,
    #[prost(bytes = "vec", optional, tag = "4")]
    pub data: Option<Vec<u8>>,
    #[prost(int64, optional, tag = "5")]
    pub seq_id: Option<i64>,
    #[prost(bool, optional, tag = "6")]
    pub deleted: Option<bool>,
    #[prost(string, optional, tag = "7")]
    pub source: Option<String>,
    #[prost(message, repeated, tag = "8")]
    pub assets: Vec<AssetEntry>,
    #[prost(string, optional, tag = "9")]
    pub signature_digest: Option<String>,
    #[prost(int64, optional, tag = "10")]
    pub last_modified: Option<i64>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct SyncStart {
    #[prost(int64, optional, tag = "1")]
    pub received_seq_id: Option<i64>,
    #[prost(message, repeated, tag = "2")]
    pub sync_table: Vec<SyncTableEntry>,
    #[prost(int32, optional, tag = "3")]
    pub version: Option<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct SyncTableEntry {
    #[prost(string, optional, tag = "1")]
    pub key: Option<String>,
    #[prost(int64, optional, tag = "2")]
    pub value: Option<i64>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, prost::Enumeration)]
#[repr(i32)]
pub enum ValueType {
    ByteArray = 1,
    String = 2,
    Double = 3,
    Float = 4,
    Long = 5,
    Int = 6,
    Byte = 7,
    Boolean = 8,
    DataBundle = 9,
    ArrayList = 10,
    StringArray = 11,
    LongArray = 12,
    AssetIndex = 13,
    NullValue = 14,
    FloatArray = 15,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Value {
    #[prost(bytes = "vec", optional, tag = "1")]
    pub value_byte_array: Option<Vec<u8>>,
    #[prost(string, optional, tag = "2")]
    pub value_string: Option<String>,
    #[prost(double, optional, tag = "3")]
    pub value_double: Option<f64>,
    #[prost(float, optional, tag = "4")]
    pub value_float: Option<f32>,
    #[prost(int64, optional, tag = "5")]
    pub value_long: Option<i64>,
    #[prost(int32, optional, tag = "6")]
    pub value_int: Option<i32>,
    #[prost(uint32, optional, tag = "7")]
    pub value_byte: Option<u32>,
    #[prost(bool, optional, tag = "8")]
    pub value_boolean: Option<bool>,
    #[prost(message, repeated, tag = "9")]
    pub value_data_bundle: Vec<Field>,
    #[prost(message, repeated, tag = "10")]
    pub value_array_list: Vec<TypedValue>,
    #[prost(string, repeated, tag = "11")]
    pub value_string_array: Vec<String>,
    #[prost(int64, repeated, packed = "false", tag = "12")]
    pub value_long_array: Vec<i64>,
    #[prost(int64, optional, tag = "13")]
    pub value_asset_index: Option<i64>,
    #[prost(float, repeated, packed = "false", tag = "14")]
    pub value_float_array: Vec<f32>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct TypedValue {
    #[prost(enumeration = "ValueType", optional, tag = "1")]
    pub r#type: Option<i32>,
    #[prost(message, optional, tag = "2")]
    pub value: Option<Value>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct Field {
    #[prost(string, optional, tag = "1")]
    pub name: Option<String>,
    #[prost(message, optional, boxed, tag = "2")]
    pub typed_value: Option<Box<TypedValue>>,
}

#[derive(Clone, PartialEq, prost::Message)]
pub struct DataBundle {
    #[prost(message, repeated, tag = "1")]
    pub field: Vec<Field>,
}
