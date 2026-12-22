//! The path of a bridged notification. The phone builds it (`K7.q` and `K7.r` of the plugin) and the
//! watch takes it apart (`RemoteStreamItemId.fromWireSafeUriPath`).

/// Prefix of every notification item. The watch's bridge listens on it.
pub const ITEM_PREFIX: &str = "/bridger/stream_item";

/// What the stock path carries for a notification without a tag.
const NULL_TAG: &str = "null_tag";

/// The parts of an item path. `key` is the system key of the notification, when the path has one.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ItemRef {
    pub node: String,
    pub package: String,
    pub id: i32,
    pub tag: Option<String>,
    pub key: Option<String>,
}

/// `/bridger/stream_item:<node>:<package>:<id>:<tag>[:<key>]`.
pub fn item_path(node: &str, package: &str, id: i32, tag: Option<&str>, key: Option<&str>) -> String {
    let tag = encode(tag.unwrap_or(NULL_TAG));
    let key = key.map(|k| format!(":{}", encode(k))).unwrap_or_default();
    format!("{ITEM_PREFIX}:{node}:{package}:{id}:{tag}{key}")
}

pub fn parse_path(path: &str) -> Option<ItemRef> {
    // Six parts, as the watch splits: the key keeps any ':' in it.
    let parts: Vec<_> = path.splitn(6, ':').collect();
    if parts.len() < 5 || parts[0] != ITEM_PREFIX {
        return None;
    }
    Some(ItemRef {
        node: parts[1].into(),
        package: parts[2].into(),
        id: parts[3].parse().ok()?,
        tag: (parts[4] != NULL_TAG).then(|| decode(parts[4])),
        key: parts.get(5).map(|k| decode(k)),
    })
}

/// The item path in a `wear://` URI. The watch writes the colons of a stored path as `%3A` (its records
/// of 2026-11-29), so percent escapes are decoded.
pub fn path_of_uri(uri: &str) -> Option<String> {
    let rest = uri.strip_prefix("wear://")?;
    let path = percent_decode(&rest[rest.find('/')?..]);
    path.strip_prefix(ITEM_PREFIX)?.starts_with(':').then_some(path)
}

/// The stock encoding of a tag or key: Android's `Uri.encode`, then `~` becomes `%7E` and every `%`
/// becomes `~`. So a space is `~20`, a colon is `~3A`, and the result has no `:` in it.
pub fn encode(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for b in text.bytes() {
        if b.is_ascii_alphanumeric() || b"_-!.'()*".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("~{b:02X}"));
        }
    }
    out
}

/// Undoes [`encode`].
pub fn decode(text: &str) -> String {
    unescape(text, b'~')
}

/// Decodes `%XX`, like `Uri.getPath()`. Leaves everything else, `~7C` included.
pub fn percent_decode(text: &str) -> String {
    unescape(text, b'%')
}

fn unescape(text: &str, mark: u8) -> String {
    let digit = |b: Option<&u8>| b.and_then(|b| (*b as char).to_digit(16)).map(|d| d as u8);
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let escaped = (bytes[i] == mark)
            .then(|| digit(bytes.get(i + 1)).zip(digit(bytes.get(i + 2))))
            .flatten();
        match escaped {
            Some((high, low)) => {
                out.push(high << 4 | low);
                i += 3;
            }
            None => {
                out.push(bytes[i]);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_item_path_is_the_stock_format() {
        assert_eq!(
            item_path("23e5c93d", "org.example", 7, None, Some("0|org.example|7|null|10123")),
            "/bridger/stream_item:23e5c93d:org.example:7:null_tag:0~7Corg.example~7C7~7Cnull~7C10123"
        );
        assert_eq!(
            item_path("23e5c93d", "org.example", 8, Some("tag"), Some("key")),
            "/bridger/stream_item:23e5c93d:org.example:8:tag:key"
        );
        assert_eq!(item_path("n", "p", -3, None, None), "/bridger/stream_item:n:p:-3:null_tag");
    }

    #[test]
    fn a_tag_or_key_decodes_back_and_holds_no_colon() {
        assert_eq!(encode("a b/c~d%e:f"), "a~20b~2Fc~7Ed~25e~3Af");
        for text in ["a b/c~d%e:f", "ü 😀", "0|org.example|7|null|10123", "a:b:c", "", "50%", "~"] {
            assert!(!encode(text).contains(':'));
            assert_eq!(decode(&encode(text)), text);
            let key = format!("{text} k");
            let parsed = parse_path(&item_path("n", "p", 1, Some(text), Some(&key))).unwrap();
            let expected = ItemRef {
                node: "n".into(),
                package: "p".into(),
                id: 1,
                tag: Some(text.into()),
                key: Some(key),
            };
            assert_eq!(parsed, expected);
        }
    }

    #[test]
    fn other_paths_are_not_items() {
        let bare = parse_path("/bridger/stream_item:n:p:3:null_tag").unwrap();
        assert_eq!((bare.tag, bare.key), (None, None));
        for path in [
            "/bridger/stream_item:n:p",
            "/bridger/stream_item:n:p:x:null_tag",
            "/bridge_mode/bridge_mode/p",
        ] {
            assert_eq!(parse_path(path), None, "{path}");
        }
    }

    #[test]
    fn the_uri_of_the_watch_has_its_colons_escaped() {
        assert_eq!(
            path_of_uri("wear://n/bridger/stream_item:n:p:3:null_tag").as_deref(),
            Some("/bridger/stream_item:n:p:3:null_tag")
        );
        assert_eq!(
            path_of_uri("wear://23e5c93d/bridger/stream_item%3A23e5c93d%3Aorg.example%3A4%3Anull_tag%3A0~7Corg.example~7C4").as_deref(),
            Some("/bridger/stream_item:23e5c93d:org.example:4:null_tag:0~7Corg.example~7C4")
        );
        assert_eq!(
            path_of_uri("wear://n/bridger/stream_item%3An%3Ap%3A3:caf%C3%A9").as_deref(),
            Some("/bridger/stream_item:n:p:3:café")
        );
        for uri in [
            "wear://n/bridge_mode/x",
            "/bridger/stream_item:n:p:3:t",
            "wear://n",
            "wear://n/bridger/stream_items:n",
        ] {
            assert_eq!(path_of_uri(uri), None, "{uri}");
        }
        assert_eq!(percent_decode("50%3A"), "50:");
        assert_eq!(percent_decode("50%3"), "50%3", "not a complete escape");
    }
}
