//! Frames on the link: `[u32 big-endian length][MessagePiece]`.

use std::io::{self, BufReader, Read};

/// The largest frame that is read into memory.
pub const MAX_FRAME: u32 = 20 * 1024 * 1024;
/// Frames up to this size are read and dropped, and the stream stays in step. A larger length cannot be
/// a length: the two sides disagree about where a frame starts, and the link must end.
pub const MAX_SKIPPED_FRAME: u32 = 256 * 1024 * 1024;

#[derive(Debug, PartialEq, Eq)]
pub enum Frame {
    Data(Vec<u8>),
    /// The length of a frame that was read and dropped.
    Skipped(u32),
}

#[derive(Debug)]
pub enum FrameError {
    /// The peer closed the link.
    End,
    /// The length is above the hard limit.
    OutOfStep(u32),
    Io(io::Error),
}

impl From<io::Error> for FrameError {
    fn from(e: io::Error) -> Self {
        match e.kind() {
            io::ErrorKind::UnexpectedEof => FrameError::End,
            _ => FrameError::Io(e),
        }
    }
}

pub struct FrameReader<R> {
    input: BufReader<R>,
    max_frame: u32,
    max_skipped: u32,
}

impl<R: Read> FrameReader<R> {
    pub fn new(input: R) -> Self {
        Self::with_limits(input, MAX_FRAME, MAX_SKIPPED_FRAME)
    }

    pub fn with_limits(input: R, max_frame: u32, max_skipped: u32) -> Self {
        Self {
            input: BufReader::new(input),
            max_frame,
            max_skipped,
        }
    }

    /// Blocks for the next frame.
    pub fn read(&mut self) -> Result<Frame, FrameError> {
        let mut prefix = [0; 4];
        self.input.read_exact(&mut prefix)?;
        let length = u32::from_be_bytes(prefix);
        if length > self.max_skipped {
            return Err(FrameError::OutOfStep(length));
        }
        let mut body = self.input.by_ref().take(length.into());
        if length > self.max_frame {
            return match io::copy(&mut body, &mut io::sink())? {
                n if n == u64::from(length) => Ok(Frame::Skipped(length)),
                _ => Err(FrameError::End),
            };
        }
        // The buffer grows with the bytes that arrive, not with what the prefix claims.
        let mut bytes = Vec::with_capacity(length.min(64 * 1024) as usize);
        match body.read_to_end(&mut bytes)? {
            n if n == length as usize => Ok(Frame::Data(bytes)),
            _ => Err(FrameError::End),
        }
    }
}

/// Appends one frame to `out`.
pub fn put_frame(out: &mut Vec<u8>, body: &[u8]) {
    out.extend_from_slice(&(body.len() as u32).to_be_bytes());
    out.extend_from_slice(body);
}

/// The bodies of the frames in bytes made by [`put_frame`].
pub fn frames(mut bytes: &[u8]) -> impl Iterator<Item = &[u8]> {
    std::iter::from_fn(move || {
        let (prefix, rest) = bytes.split_first_chunk::<4>()?;
        let (body, rest) = rest.split_at_checked(u32::from_be_bytes(*prefix) as usize)?;
        bytes = rest;
        Some(body)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Serves its data in reads of the given sizes, as RFCOMM cuts a stream into packets.
    struct Chunked<'a> {
        data: &'a [u8],
        sizes: Vec<usize>,
        next: usize,
    }

    impl Read for Chunked<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let size = self.sizes[self.next % self.sizes.len()];
            self.next += 1;
            let n = size.min(buf.len()).min(self.data.len());
            buf[..n].copy_from_slice(&self.data[..n]);
            self.data = &self.data[n..];
            Ok(n)
        }
    }

    fn read_all(data: &[u8], sizes: &[usize]) -> (Vec<Frame>, FrameError) {
        let mut reader = FrameReader::with_limits(
            Chunked {
                data,
                sizes: sizes.to_vec(),
                next: 0,
            },
            1024,
            1 << 20,
        );
        let mut frames = Vec::new();
        loop {
            match reader.read() {
                Ok(frame) => frames.push(frame),
                Err(e) => return (frames, e),
            }
        }
    }

    fn stream(bodies: &[Vec<u8>]) -> Vec<u8> {
        let mut out = Vec::new();
        bodies.iter().for_each(|b| put_frame(&mut out, b));
        out
    }

    #[test]
    fn a_frame_is_a_big_endian_length_and_the_body() {
        let bytes = stream(&[vec![7; 0x0102], vec![9]]);
        assert_eq!(&bytes[..4], [0, 0, 1, 2]);
        assert_eq!(&bytes[4 + 0x0102..], [0, 0, 0, 1, 9]);
        assert_eq!(frames(&bytes).map(<[u8]>::len).collect::<Vec<_>>(), [0x0102, 1]);
    }

    #[test]
    fn frames_survive_any_cut_of_the_stream() {
        let bodies: Vec<Vec<u8>> = [0, 1, 300, 2]
            .into_iter()
            .chain((1..10).map(|n| n * 37))
            .map(|n| (0..n).map(|i| i as u8).collect())
            .collect();
        let bytes = stream(&bodies);
        for sizes in [&[usize::MAX][..], &[1], &[2, 3, 1, 1000, 5, 7], &[13, 64, 1, 29]] {
            let (frames, end) = read_all(&bytes, sizes);
            assert_eq!(frames, bodies.iter().cloned().map(Frame::Data).collect::<Vec<_>>(), "cut {sizes:?}");
            assert!(matches!(end, FrameError::End));
        }
    }

    #[test]
    fn a_large_frame_is_skipped_and_the_stream_stays_in_step() {
        let (frames, _) = read_all(&stream(&[vec![1; 5000], vec![42]]), &[333]);
        assert_eq!(frames, [Frame::Skipped(5000), Frame::Data(vec![42])]);
    }

    #[test]
    fn an_impossible_length_is_fatal_and_a_cut_frame_is_the_end() {
        let (frames, error) = read_all(&[0xff, 0xff, 0xff, 0xff, 1, 2, 3], &[7]);
        assert!(frames.is_empty() && matches!(error, FrameError::OutOfStep(u32::MAX)));
        for cut in [&[0, 0, 0, 10, 1, 2, 3][..], &[0, 0], &[0, 0, 0x10, 0, 1]] {
            let (frames, error) = read_all(cut, &[2]);
            assert!(frames.is_empty() && matches!(error, FrameError::End));
        }
    }
}
