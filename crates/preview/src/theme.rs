//! The Material You colors: one seed color gives every role of the light and the dark scheme.
//!
//! This file can be used in any crate that has the generated Slint types in `crate::ui`.

use material_colors::{color::Rgb, dynamic_color::Variant, theme::ThemeBuilder};
use slint::{Color, ComponentHandle};

use crate::ui::{AppWindow, Palette, Scheme};

/// The seed when the system gives no color.
pub const DEFAULT_SEED: u32 = 0x315A75;

fn color(rgb: Rgb) -> Color {
    Color::from_rgb_u8(rgb.red, rgb.green, rgb.blue)
}

/// Sets the palette from `seed`, 0xRRGGBB (an alpha byte is ignored). Does nothing when it is already set.
pub fn apply(ui: &AppWindow, seed: u32, dark: bool) {
    let seed = Rgb::new((seed >> 16) as u8, (seed >> 8) as u8, seed as u8);
    let active = ui.global::<Scheme>();
    if active.get_configured() && active.get_dark() == dark && active.get_seed() == color(seed) {
        return;
    }
    let schemes = ThemeBuilder::with_source(seed).variant(Variant::TonalSpot).build().schemes;
    let roles = if dark { schemes.dark } else { schemes.light };
    let palette = ui.global::<Palette>();
    macro_rules! set_roles {
        ($($set:ident => $role:ident),* $(,)?) => { $(palette.$set(color(roles.$role));)* };
    }
    set_roles!(
        set_primary => primary, set_on_primary => on_primary,
        set_primary_container => primary_container, set_on_primary_container => on_primary_container,
        set_secondary => secondary, set_on_secondary => on_secondary,
        set_secondary_container => secondary_container, set_on_secondary_container => on_secondary_container,
        set_tertiary => tertiary, set_on_tertiary => on_tertiary,
        set_tertiary_container => tertiary_container, set_on_tertiary_container => on_tertiary_container,
        set_error => error, set_on_error => on_error,
        set_error_container => error_container, set_on_error_container => on_error_container,
        set_surface => surface, set_on_surface => on_surface, set_on_surface_variant => on_surface_variant,
        set_surface_dim => surface_dim, set_surface_bright => surface_bright,
        set_surface_container_lowest => surface_container_lowest, set_surface_container_low => surface_container_low,
        set_surface_container => surface_container, set_surface_container_high => surface_container_high,
        set_surface_container_highest => surface_container_highest, set_surface_variant => surface_variant,
        set_outline => outline, set_outline_variant => outline_variant, set_inverse_surface => inverse_surface,
        set_inverse_on_surface => inverse_on_surface, set_inverse_primary => inverse_primary, set_scrim => scrim,
    );
    active.set_dark(dark);
    active.set_seed(color(seed));
    active.set_configured(true);
}
