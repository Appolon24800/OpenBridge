//! Assets, which cross the link as `FilePiece`s.

use crate::digest::digest;
use crate::pieces::{Assemblies, PartKey, Problem, ProblemKind};
use crate::proto::FilePiece;

/// The size of the pieces of an outbound asset. Stock nodes use it too.
pub const ASSET_PIECE: usize = 12215;

/// An asset whose bytes match its digest.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Asset {
    pub digest: String,
    pub data: Vec<u8>,
}

impl Assemblies {
    /// Adds a piece to its file. Returns the asset with the last piece.
    pub fn file_piece(&mut self, piece: &FilePiece, problems: &mut Vec<Problem>) -> Option<Asset> {
        match self.accept_file(piece, problems) {
            Ok(asset) => asset,
            Err(message) => {
                problems.push(Problem::new(ProblemKind::Asset, message));
                None
            }
        }
    }

    fn accept_file(&mut self, piece: &FilePiece, problems: &mut Vec<Problem>) -> Result<Option<Asset>, String> {
        let name = piece.file_name.as_ref().ok_or("A file piece without a name")?;
        let key = PartKey::Asset(name.clone());
        if !self.append(&key, piece.piece.as_deref().unwrap_or_default(), problems) {
            return Err(format!("The asset {name} is too large"));
        }
        if piece.final_piece != Some(true) {
            return Ok(None);
        }
        let data = self.take(&key).map(|p| p.data).unwrap_or_default();
        let expected = piece
            .digest
            .as_ref()
            .ok_or_else(|| format!("The last piece of {name} has no digest"))?;
        let actual = digest(&data);
        if actual != *expected {
            return Err(format!("The asset {name} has the digest {actual}, not {expected}"));
        }
        Ok(Some(Asset { digest: actual, data }))
    }
}

/// The pieces of `data`. The last one has the digest. An empty asset is one empty piece.
pub(crate) fn file_pieces<'a>(name: &'a str, digest: &'a str, data: &'a [u8]) -> impl Iterator<Item = FilePiece> + 'a {
    let count = data.len().div_ceil(ASSET_PIECE).max(1);
    (0..count).map(move |i| {
        let last = i + 1 == count;
        let end = data.len().min((i + 1) * ASSET_PIECE);
        FilePiece {
            file_name: Some(name.into()),
            final_piece: Some(last),
            piece: Some(data[i * ASSET_PIECE..end].to_vec()),
            digest: last.then(|| digest.into()),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_asset_goes_in_pieces_and_comes_back() {
        for (size, count) in [(0, 1), (1, 1), (ASSET_PIECE, 1), (ASSET_PIECE + 1, 2), (30_000, 3)] {
            let data: Vec<u8> = (0..size).map(|i| i as u8).collect();
            let name = digest(&data);
            let pieces: Vec<_> = file_pieces("f", &name, &data).collect();
            assert_eq!(pieces.len(), count, "{size} bytes");
            assert!(pieces[..count - 1]
                .iter()
                .all(|p| p.digest.is_none() && p.final_piece == Some(false)));
            let (mut parts, mut problems) = (Assemblies::default(), vec![]);
            let got = pieces.iter().filter_map(|p| parts.file_piece(p, &mut problems)).last();
            assert_eq!(got, Some(Asset { digest: name, data }));
            assert!(problems.is_empty() && parts.is_empty());
        }
    }

    #[test]
    fn a_broken_asset_is_reported() {
        let last = |name: Option<&str>, digest: Option<&str>| FilePiece {
            file_name: name.map(Into::into),
            final_piece: Some(true),
            piece: Some(b"abc".to_vec()),
            digest: digest.map(Into::into),
        };
        let (mut parts, mut problems) = (Assemblies::with_limits(10, 4), vec![]);
        for piece in [last(None, Some("x")), last(Some("f"), None), last(Some("f"), Some("wrong"))] {
            assert_eq!(parts.file_piece(&piece, &mut problems), None);
        }
        let large = FilePiece {
            file_name: Some("g".into()),
            piece: Some(vec![0; 11]),
            ..Default::default()
        };
        assert_eq!(parts.file_piece(&large, &mut problems), None);
        assert_eq!(problems.iter().map(|p| p.kind).collect::<Vec<_>>(), [ProblemKind::Asset; 4]);
        assert!(parts.is_empty());
    }
}
