//! Replays the captures of a real session. They are private and not in Git, so the test needs the files on
//! this machine and passes without them.

use std::path::PathBuf;

use openbridge_transport::fakewatch::whole_piece;
use openbridge_transport::pieces::{Assemblies, PieceEncoder};
use prost::Message;

/// The checkout on the user's machines that holds the captures.
fn captures() -> Vec<PathBuf> {
    let Some(home) = std::env::home_dir() else { return Vec::new() };
    let dir = home.join("Projects/OpenBridge/captures");
    [
        "2026-11-28_companion-identity/run3/20261128-233617_rfcomm_s02.frames.csv",
        "2026-11-29_notification-bridge/20261129-004550_rfcomm_s01.frames.csv",
    ]
    .iter()
    .map(|f| dir.join(f))
    .filter(|f| f.exists())
    .collect()
}

#[test]
fn a_real_session_decodes_without_a_problem() {
    for path in captures() {
        let text = std::fs::read_to_string(&path).unwrap();
        let (mut parts, mut problems) = (Assemblies::default(), Vec::new());
        let (mut frames, mut messages, mut unknown, mut assets) = (0, 0, 0, 0);
        for line in text.lines().skip(1) {
            let columns: Vec<_> = line.split(',').collect();
            let [seq, direction, length, hex] = columns[..] else {
                panic!("a line with other columns")
            };
            let bytes: Vec<u8> = (0..hex.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
                .collect();
            assert_eq!(bytes.len(), length.parse::<usize>().unwrap());
            if direction == "TX" {
                // What the Kotlin app sent comes out of this encoder byte for byte.
                let message = Assemblies::default().message(&bytes, &mut problems).unwrap();
                assert!(PieceEncoder::new(None).encode(message.clone())[4..] == bytes, "frame {seq} differs");
                assert!(whole_piece(&message).encode_to_vec().len() == bytes.len());
                continue;
            }
            frames += 1;
            let Some(message) = parts.message(&bytes, &mut problems) else {
                continue;
            };
            messages += 1;
            unknown += usize::from(message.encoded_len() == 0);
            if let Some(piece) = &message.file_piece {
                assets += usize::from(parts.file_piece(piece, &mut problems).is_some());
            }
        }
        // Counts only: the content is private.
        assert_eq!(problems.len(), 0, "{:?}", problems.iter().map(|p| p.kind).collect::<Vec<_>>());
        assert_eq!(unknown, 0);
        assert!(frames > 500 && messages > 0, "{frames} frames, {messages} messages");
        println!("{frames} frames, {messages} messages, {assets} assets");
    }
}
