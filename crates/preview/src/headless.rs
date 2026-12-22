//! A window in memory with a clock the caller moves, so that a picture does not depend on the machine.

use std::cell::Cell;
use std::error::Error;
use std::fs::File;
use std::io::BufWriter;
use std::path::Path;
use std::rc::Rc;
use std::time::Duration;

use slint::platform::software_renderer::{MinimalSoftwareWindow, RepaintBufferType};
use slint::platform::{Platform, WindowAdapter, WindowEvent};
use slint::{ComponentHandle, LogicalPosition, LogicalSize, PhysicalSize, PlatformError, Rgb8Pixel};

use crate::ui::AppWindow;

struct Headless {
    window: Rc<MinimalSoftwareWindow>,
    now: Rc<Cell<Duration>>,
}

impl Platform for Headless {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, PlatformError> {
        Ok(self.window.clone())
    }

    fn duration_since_start(&self) -> Duration {
        self.now.get()
    }
}

pub struct Preview {
    pub ui: AppWindow,
    window: Rc<MinimalSoftwareWindow>,
    now: Rc<Cell<Duration>>,
    scale: f32,
}

impl Preview {
    pub fn new(scale: f32) -> Result<Self, Box<dyn Error>> {
        let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
        let now = Rc::new(Cell::new(Duration::ZERO));
        slint::platform::set_platform(Box::new(Headless {
            window: window.clone(),
            now: now.clone(),
        }))?;
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: scale });
        let ui = AppWindow::new()?;
        ui.show()?;
        Ok(Self { ui, window, now, scale })
    }

    /// A size in logical pixels.
    pub fn resize(&self, width: u32, height: u32) {
        let physical = |v: u32| (v as f32 * self.scale).round() as u32;
        self.window.set_size(PhysicalSize::new(physical(width), physical(height)));
    }

    /// The width in logical pixels.
    pub fn width(&self) -> f32 {
        self.window.size().width as f32 / self.scale
    }

    /// Covers the bottom of the window with a keyboard of this height, 0 to close it.
    pub fn keyboard(&self, height: f32) {
        let window = self.window.size().to_logical(self.scale);
        self.ui.window().set_virtual_keyboard(
            LogicalPosition::new(0.0, window.height - height),
            LogicalSize::new(if height > 0.0 { window.width } else { 0.0 }, height),
            i_slint_core::InternalToken,
        );
    }

    pub fn send(&self, event: WindowEvent) {
        self.window.dispatch_event(event);
    }

    /// Moves the clock forward in frames of 16 ms. Drawing is slow, so only the last two are drawn:
    /// a list creates its rows in the first, and the second shows what they changed.
    pub fn advance(&self, ms: u64) {
        let frames = ms.div_ceil(16);
        for frame in 0..frames {
            self.now.set(self.now.get() + Duration::from_millis(16));
            slint::platform::update_timers_and_animations();
            if frame + 2 >= frames {
                self.window.request_redraw();
                self.draw();
            }
        }
    }

    fn draw(&self) -> (PhysicalSize, Vec<Rgb8Pixel>) {
        let size = self.window.size();
        let mut buffer = vec![Rgb8Pixel::default(); (size.width * size.height) as usize];
        self.window.draw_if_needed(|renderer| {
            renderer.render(&mut buffer, size.width as usize);
        });
        (size, buffer)
    }

    pub fn save(&self, path: &Path) -> Result<(), Box<dyn Error>> {
        self.window.request_redraw();
        let (size, pixels) = self.draw();
        let bytes: Vec<u8> = pixels.iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        let mut encoder = png::Encoder::new(BufWriter::new(File::create(path)?), size.width, size.height);
        encoder.set_color(png::ColorType::Rgb);
        encoder.set_depth(png::BitDepth::Eight);
        encoder.write_header()?.write_image_data(&bytes)?;
        Ok(())
    }
}
