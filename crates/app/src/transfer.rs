//! The request for the watch's transfer popup, over its Bluetooth LE channel
//! (docs/samsung/transfer-channel.md). This is the path of a phone that is not a Samsung: one plain
//! JSON message. The reset byte of Samsung's fallback is never sent.

pub const SERVICE: &str = "eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6";
pub const CHARACTERISTIC: &str = "2fb6a5aa-1219-4129-bc97-dd4df70613cd";
pub const MTU: i32 = 512;

const JSON: u8 = 2;
const JSON_OTHER_BRAND: u8 = 12;
const MAX_PAYLOAD: usize = 1 << 20;

/// `[type][length, 4 bytes][JSON]`.
pub fn request() -> Vec<u8> {
    let body = br#"{"msgId":"msg_popup_request","sender":"phone","data":{"category":2}}"#;
    let mut out = vec![JSON_OTHER_BRAND];
    out.extend((body.len() as u32).to_be_bytes());
    out.extend(body);
    out
}

/// Collects the watch's notifications until its answer is whole.
#[derive(Default)]
pub struct Reply {
    received: Vec<u8>,
}

impl Reply {
    /// `Some` ends the exchange: what the user must do now, or why it did not work.
    pub fn feed(&mut self, chunk: &[u8]) -> Option<Result<&'static str, &'static str>> {
        self.received.extend_from_slice(chunk);
        while self.received.len() >= 5 {
            let length = u32::from_be_bytes(self.received[1..5].try_into().unwrap()) as usize;
            if length > MAX_PAYLOAD {
                return Some(Err("The watch sent an invalid answer"));
            }
            if self.received.len() < 5 + length {
                return None;
            }
            let frame: Vec<u8> = self.received.drain(..5 + length).collect();
            if matches!(frame[0], JSON | JSON_OTHER_BRAND) {
                if let Some(end) = answer(&frame[5..]) {
                    return Some(end);
                }
            }
        }
        None
    }
}

fn answer(body: &[u8]) -> Option<Result<&'static str, &'static str>> {
    let message: serde_json::Value = serde_json::from_slice(body).ok()?;
    if message["msgId"] != "msg_popup_response" {
        return None;
    }
    let data = &message["data"];
    Some(match (data["result"].as_bool(), data["category"].as_i64()) {
        (Some(false), _) => Err("The watch declined the transfer"),
        (Some(true), Some(0)) => Err("The watch cannot be transferred in its current state"),
        (Some(true), Some(_)) => Ok("On the watch, open Settings, General, Transfer watch"),
        _ => Err("The watch sent an invalid answer"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(kind: u8, body: &str) -> Vec<u8> {
        let mut out = vec![kind];
        out.extend((body.len() as u32).to_be_bytes());
        out.extend(body.as_bytes());
        out
    }

    #[test]
    fn the_request_is_one_plain_message() {
        let r = request();
        assert_eq!(r[..5], [12, 0, 0, 0, 68]);
        assert_eq!(r.len(), 73);
    }

    #[test]
    fn an_answer_in_pieces_after_another_message() {
        let mut bytes = frame(2, r#"{"msgId":"other"}"#);
        bytes.extend(frame(12, r#"{"msgId":"msg_popup_response","data":{"result":true,"category":2}}"#));
        let mut reply = Reply::default();
        let mut end = None;
        for chunk in bytes.chunks(7) {
            end = end.or(reply.feed(chunk));
        }
        assert!(end.unwrap().is_ok());
    }

    #[test]
    fn refusals() {
        let ends = |body: &str| Reply::default().feed(&frame(2, body)).unwrap();
        assert!(ends(r#"{"msgId":"msg_popup_response","data":{"result":false,"category":2}}"#)
            .unwrap_err()
            .contains("declined"));
        assert!(ends(r#"{"msgId":"msg_popup_response","data":{"result":true,"category":0}}"#)
            .unwrap_err()
            .contains("current state"));
        assert!(ends(r#"{"msgId":"msg_popup_response"}"#).unwrap_err().contains("invalid"));
        assert!(Reply::default().feed(&[2, 0xFF, 0xFF, 0xFF, 0xFF]).unwrap().is_err());
    }
}
