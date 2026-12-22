//! The digest the data layer names pieces and assets by: SHA-1 in URL-safe Base64 without padding.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use sha1::{Digest, Sha1};

pub fn digest(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(Sha1::digest(bytes))
}
