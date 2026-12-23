//! The watch faces: the favorites of the watch, the one it shows, and the installed ones.
//!
//! The watch publishes them as data items, each with its picture as an asset. The names of the messages
//! are those of its WearServices (`com.google.android.clockwork.api.common.watchfaces`).
//! Record: docs/samsung/watch-control.md.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use openbridge_transport::proto::{DataBundle, SetDataItem};
use prost::Message;
use serde::{Deserialize, Serialize};

use crate::bundle::Read;
use crate::lock;

const FAVORITE: &str = "/favorites/data/favorite/";
const ORDER: &str = "/favorites/data/favorites_order";
const ACTIVE: &str = "/active/data/active_watch_face";
const INSTALLED: &str = "/watch_face/";

/// A picture of a face has some 100 KB.
const MAX_PICTURE: usize = 4 * 1024 * 1024;

pub(super) const PREFIXES: [&str; 3] = ["/favorites/data/", ACTIVE, INSTALLED];

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Faces {
    favorites: BTreeMap<i32, Favorite>,
    order: Vec<i32>,
    active: Option<i32>,
    /// By component, `package/class`.
    installed: BTreeMap<String, Installed>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
struct Favorite {
    component: String,
    picture: String,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
struct Installed {
    name: String,
    picture: String,
    /// The watch takes it as a favorite more than once, each with its own style.
    several: bool,
}

/// A face ready to show.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Face {
    /// The favorite, or `None` for a face that is installed and no favorite.
    pub id: Option<i32>,
    pub component: String,
    pub name: String,
    /// The digest of its picture. Empty when it has none.
    pub picture: String,
    pub active: bool,
}

#[derive(Clone, PartialEq, Message)]
pub(crate) struct Text {
    #[prost(string, tag = "1")]
    pub value: String,
}

#[derive(Clone, Copy, PartialEq, Message)]
pub(crate) struct Int {
    #[prost(int32, tag = "1")]
    pub value: i32,
}

#[derive(Clone, PartialEq, Message)]
struct FavoriteItem {
    #[prost(message, optional, tag = "1")]
    id: Option<Int>,
    #[prost(message, optional, tag = "2")]
    component: Option<Text>,
    #[prost(message, optional, tag = "5")]
    picture_key: Option<Text>,
}

#[derive(Clone, PartialEq, Message)]
struct OrderItem {
    #[prost(int32, repeated, tag = "1")]
    ids: Vec<i32>,
}

#[derive(Clone, PartialEq, Message)]
struct ActiveItem {
    /// Absent while the watch shows its fallback face.
    #[prost(message, optional, tag = "2")]
    favorite: Option<Int>,
}

fn asset(item: &SetDataItem, key: Option<&str>) -> String {
    item.assets
        .iter()
        .find(|a| key.is_none_or(|key| a.key.as_deref() == Some(key)))
        .and_then(|a| a.value.as_ref()?.digest.clone())
        .unwrap_or_default()
}

impl Faces {
    /// Takes over an item. False when it is not about faces.
    pub(super) fn read_item(&mut self, path: &str, item: &SetDataItem) -> bool {
        // The stock paths of the favorites end with a slash.
        if let Some(id) = path.strip_prefix(FAVORITE) {
            let Ok(id) = id.trim_end_matches('/').parse::<i32>() else {
                return true;
            };
            if item.deleted() {
                self.favorites.remove(&id);
            } else if let Ok(favorite) = FavoriteItem::decode(item.data()) {
                let key = favorite.picture_key.as_ref().map(|k| k.value.as_str());
                self.favorites.insert(
                    id,
                    Favorite {
                        component: favorite.component.unwrap_or_default().value,
                        picture: asset(item, key),
                    },
                );
            }
        } else if path == ORDER {
            if let (false, Ok(order)) = (item.deleted(), OrderItem::decode(item.data())) {
                self.order = order.ids;
            }
        } else if path == ACTIVE {
            if let (false, Ok(active)) = (item.deleted(), ActiveItem::decode(item.data())) {
                self.active = active.favorite.map(|f| f.value);
            }
        } else if let Some(component) = path.strip_prefix(INSTALLED) {
            let component = component.trim_end_matches('/');
            if item.deleted() {
                self.installed.remove(component);
            } else if let Ok(face) = DataBundle::decode(item.data()) {
                self.installed.insert(
                    component.into(),
                    Installed {
                        name: face.string("KEY_WATCH_FACE_DISPLAYED_NAME").unwrap_or_default().into(),
                        picture: asset(item, None),
                        several: face.boolean("KEY_WATCH_FACE_MULTIPLE_FAVORITES_OPT_IN").unwrap_or(false),
                    },
                );
            }
        } else {
            return false;
        }
        true
    }

    pub(super) fn set_active(&mut self, id: i32) {
        self.active = Some(id);
    }

    /// The favorites in the order of the watch. `label` names an app by its package.
    pub(super) fn favorites(&self, label: impl Fn(&str) -> Option<String>) -> Vec<Face> {
        let ordered = self.order.iter().filter(|id| self.favorites.contains_key(id));
        let rest = self.favorites.keys().filter(|id| !self.order.contains(id));
        ordered
            .chain(rest)
            .map(|id| {
                let favorite = &self.favorites[id];
                Face {
                    id: Some(*id),
                    name: self.name(&favorite.component, &label),
                    component: favorite.component.clone(),
                    picture: favorite.picture.clone(),
                    active: self.active == Some(*id),
                }
            })
            .collect()
    }

    /// The installed faces the watch would take as a new favorite.
    pub(super) fn addable(&self, label: impl Fn(&str) -> Option<String>) -> Vec<Face> {
        let taken: BTreeSet<&str> = self.favorites.values().map(|f| f.component.as_str()).collect();
        let mut faces: Vec<Face> = self
            .installed
            .iter()
            .filter(|(component, face)| face.several || !taken.contains(component.as_str()))
            .map(|(component, face)| Face {
                id: None,
                component: component.clone(),
                name: self.name(component, &label),
                picture: face.picture.clone(),
                active: false,
            })
            .collect();
        faces.sort_by_key(|f| f.name.to_lowercase());
        faces
    }

    fn name(&self, component: &str, label: impl Fn(&str) -> Option<String>) -> String {
        let known = self.installed.get(component).map(|f| f.name.clone());
        let package = component.split('/').next().unwrap_or_default();
        known
            .filter(|n| !n.is_empty())
            .or_else(|| label(package).filter(|n| !n.is_empty()))
            .unwrap_or_else(|| package.rsplit('.').next().unwrap_or_default().into())
    }

    fn pictures(&self) -> BTreeSet<&str> {
        let favorites = self.favorites.values().map(|f| f.picture.as_str());
        let installed = self.installed.values().map(|f| f.picture.as_str());
        favorites.chain(installed).filter(|p| !p.is_empty()).collect()
    }
}

/// The pictures by digest.
pub type PictureMap = Arc<HashMap<String, Arc<[u8]>>>;

/// The pictures of the faces, on disk and in memory. The watch sends one only when it is asked for.
pub(super) struct Pictures {
    dir: Option<PathBuf>,
    held: Mutex<PictureMap>,
    /// On this connection. A favorite and its installed face can have the same picture.
    asked: Mutex<BTreeSet<String>>,
}

/// A digest comes from the watch and names a file here: only the characters of its base64 pass.
fn is_name(digest: &str) -> bool {
    !digest.is_empty() && digest.len() <= 64 && digest.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

impl Pictures {
    pub fn new(dir: Option<PathBuf>) -> Self {
        Self {
            dir,
            held: Mutex::default(),
            asked: Mutex::default(),
        }
    }

    pub fn new_connection(&self) {
        lock(&self.asked).clear();
    }

    /// True once for each picture of a connection.
    pub fn ask(&self, digest: &str) -> bool {
        lock(&self.asked).insert(digest.into())
    }

    fn has(&self, digest: &str) -> bool {
        lock(&self.held).contains_key(digest) || self.dir.as_ref().is_some_and(|d| d.join(digest).is_file())
    }

    /// The pictures of `faces` that are not here yet.
    pub fn missing(&self, faces: &Faces) -> Vec<String> {
        let wanted = faces.pictures().into_iter().filter(|p| is_name(p) && !self.has(p));
        wanted.map(Into::into).collect()
    }

    /// Keeps an asset when it is a picture of `faces`. True when it is new.
    pub fn keep(&self, faces: &Faces, digest: &str, data: &[u8]) -> bool {
        if !is_name(digest) || data.len() > MAX_PICTURE || !faces.pictures().contains(digest) || self.has(digest) {
            return false;
        }
        if let Some(dir) = &self.dir {
            // Without the file the picture is asked for again after a restart.
            let _ = std::fs::create_dir_all(dir).and_then(|()| std::fs::write(dir.join(digest), data));
        }
        Arc::make_mut(&mut lock(&self.held)).insert(digest.into(), data.into());
        true
    }

    /// Everything there is for `faces`. Reads from the disk what is not in memory.
    pub fn load(&self, faces: &Faces) -> PictureMap {
        let mut held = lock(&self.held);
        for digest in faces.pictures() {
            if held.contains_key(digest) || !is_name(digest) {
                continue;
            }
            if let Some(data) = self.dir.as_ref().and_then(|d| std::fs::read(d.join(digest)).ok()) {
                Arc::make_mut(&mut held).insert(digest.into(), data.into());
            }
        }
        held.clone()
    }

    /// Removes the pictures that no face has any more.
    pub fn prune(&self, faces: &Faces) {
        let used = faces.pictures();
        let mut held = lock(&self.held);
        if held.keys().any(|k| !used.contains(k.as_str())) {
            Arc::make_mut(&mut held).retain(|k, _| used.contains(k.as_str()));
        }
        for file in self.dir.iter().filter_map(|d| std::fs::read_dir(d).ok()).flatten().flatten() {
            if !used.contains(file.file_name().to_string_lossy().as_ref()) {
                let _ = std::fs::remove_file(file.path());
            }
        }
    }
}
