//! The health data of the watch: Samsung Health's data sync, and its way into Health Connect.
//!
//! [`HealthSync`] speaks with the watch's Samsung Health and hands each chunk of rows to the
//! [`Importer`], which saves it before the watch gets its answer and writes it into Health Connect
//! through a [`Provider`]. Evidence for the protocol: docs/health/samsung-health-sync.md.

mod capture;
mod import;
mod inbox;
pub mod messages;
pub mod records;
pub mod rows;
mod store;
mod sync;
#[cfg(test)]
mod testing;

use std::sync::Arc;

pub use capture::{CaptureLog, Exchange};
pub use import::{Availability, Importer, ImporterConfig, Provider, ProviderStatus, Status};
pub use records::Record;
pub use store::{Store, Written};
pub use sync::{HealthSync, Host, SyncConfig, SyncStatus};

/// A setting, read each time it matters.
pub type Switch = Arc<dyn Fn() -> bool + Send + Sync>;

/// Now, in epoch milliseconds.
fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as i64)
}
