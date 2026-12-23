//! The JNI side of docs/rust/contracts.md: the calls of `object Native`, and [`Platform`] over
//! `object Platform`.

use std::io::{self, Read, Write};
use std::sync::{Arc, OnceLock};

use jni::errors::{Error, LogErrorAndDefault};
use jni::objects::{Global, JByteArray, JClass, JObject, JObjectArray, JString};
use jni::signature::RuntimeMethodSignature;
use jni::strings::JNIString;
use jni::sys::{jboolean, jint};
use jni::{jni_str, Env, EnvUnowned, JValue, JValueOwned, JavaVM};
use openbridge_transport::Stream;

use crate::engine::{Engine, Event};
use crate::platform::{Arg, Platform, PlatformError, Result};
use crate::ui;

static CLASS: OnceLock<Global<JClass<'static>>> = OnceLock::new();
static ENGINE: OnceLock<Arc<Engine>> = OnceLock::new();

type Call<T> = std::result::Result<T, Error>;

pub fn engine() -> Option<&'static Arc<Engine>> {
    ENGINE.get()
}

// ---- Rust calls Kotlin

struct Android;

fn failure(error: Error) -> PlatformError {
    match error {
        Error::CaughtJavaException { name, msg, .. } => PlatformError {
            denied: name.ends_with("SecurityException"),
            message: if msg.is_empty() || msg == "null" { name } else { msg },
        },
        other => PlatformError::new(other.to_string()),
    }
}

fn with_class<T>(f: impl FnOnce(&mut Env<'_>, &JClass<'_>) -> Call<T>) -> Result<T> {
    let class = CLASS.get().ok_or_else(|| PlatformError::new("the app has not started"))?;
    let vm = JavaVM::singleton().map_err(failure)?;
    vm.attach_current_thread(|env| f(env, class)).map_err(failure)
}

/// Calls `Platform.<name>`. The signature follows from the arguments and `returns`.
fn call<T>(name: &str, args: &[Arg], returns: &str, take: impl FnOnce(&mut Env<'_>, JValueOwned<'_>) -> Call<T>) -> Result<T> {
    with_class(|env, class| {
        let mut signature = String::from("(");
        let mut objects: Vec<JObject> = Vec::with_capacity(args.len());
        for arg in args {
            let (kind, object) = match arg {
                Arg::Int(_) => ("I", JObject::null()),
                Arg::Long(_) => ("J", JObject::null()),
                Arg::Bool(_) => ("Z", JObject::null()),
                Arg::Text(text) => ("Ljava/lang/String;", env.new_string(text)?.into()),
                Arg::Null => ("Ljava/lang/String;", JObject::null()),
                Arg::Bytes(bytes) => ("[B", env.byte_array_from_slice(bytes)?.into()),
            };
            signature += kind;
            objects.push(object);
        }
        signature += ")";
        signature += returns;
        let values: Vec<JValue> = args
            .iter()
            .zip(&objects)
            .map(|(arg, object)| match arg {
                Arg::Int(v) => JValue::Int(*v),
                Arg::Long(v) => JValue::Long(*v),
                Arg::Bool(v) => JValue::Bool(*v),
                _ => JValue::Object(object),
            })
            .collect();
        let signature = RuntimeMethodSignature::from_str(&signature)?;
        let value = env.call_static_method(class, JNIString::from(name), signature.method_signature(), &values)?;
        take(env, value)
    })
}

impl Platform for Android {
    fn act(&self, name: &str, args: &[Arg]) -> Result<()> {
        call(name, args, "V", |_, _| Ok(()))
    }
    fn ask(&self, name: &str, args: &[Arg]) -> Result<bool> {
        call(name, args, "Z", |_, v| v.z())
    }
    fn text(&self, name: &str, args: &[Arg]) -> Result<String> {
        call(name, args, "Ljava/lang/String;", |env, v| {
            let object = v.l()?;
            Ok(text(env, &env.cast_local::<JString>(object)?)?.unwrap_or_default())
        })
    }
    fn number(&self, name: &str, args: &[Arg]) -> Result<i32> {
        call(name, args, "I", |_, v| v.i())
    }
    fn bytes(&self, name: &str, args: &[Arg]) -> Result<Option<Vec<u8>>> {
        call(name, args, "[B", |env, v| {
            let object = v.l()?;
            if object.is_null() {
                return Ok(None);
            }
            let array = env.cast_local::<JByteArray>(object)?;
            env.convert_byte_array(&array).map(Some)
        })
    }
    fn stream(self: Arc<Self>, handle: i32) -> Stream {
        Stream {
            reader: Box::new(SocketReader {
                handle,
                array: None,
                data: Vec::new(),
                at: 0,
            }),
            writer: Box::new(SocketWriter { handle }),
            closer: Arc::new(move || {
                let _ = Android.act("close", &[Arg::Int(handle)]);
            }),
        }
    }
}

const READ_SIZE: usize = 16 * 1024;

/// Reads a socket through one Java array that it keeps, so a busy link makes no garbage.
struct SocketReader {
    handle: i32,
    array: Option<Global<JByteArray<'static>>>,
    data: Vec<u8>,
    at: usize,
}

impl SocketReader {
    fn fill(&mut self) -> Result<()> {
        let handle = self.handle;
        let array = &mut self.array;
        self.data = with_class(|env, class| {
            if array.is_none() {
                let local = env.new_byte_array(READ_SIZE)?;
                *array = Some(env.new_global_ref(local)?);
            }
            let array = array.as_ref().unwrap();
            let count = env
                .call_static_method(
                    class,
                    jni_str!("read"),
                    jni::jni_sig!("(I[B)I"),
                    &[JValue::Int(handle), JValue::Object(array.as_ref())],
                )?
                .i()?;
            let mut data = vec![0i8; count.max(0) as usize];
            array.get_region(env, 0, &mut data)?;
            Ok(data.into_iter().map(|b| b as u8).collect())
        })?;
        self.at = 0;
        Ok(())
    }
}

impl Read for SocketReader {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if self.at == self.data.len() {
            self.fill()?;
        }
        let n = out.len().min(self.data.len() - self.at);
        out[..n].copy_from_slice(&self.data[self.at..self.at + n]);
        self.at += n;
        Ok(n)
    }
}

struct SocketWriter {
    handle: i32,
}

impl Write for SocketWriter {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        Android.act("write", &[Arg::Int(self.handle), Arg::Bytes(data)])?;
        Ok(data.len())
    }
    /// `Platform.write` flushes.
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

// ---- Kotlin calls Rust

fn text(env: &Env<'_>, value: &JString<'_>) -> Call<Option<String>> {
    if value.is_null() {
        return Ok(None);
    }
    value.try_to_string(env).map(Some)
}

fn images(env: &mut Env<'_>, array: &JObjectArray<'_, JByteArray<'_>>) -> Call<Vec<Vec<u8>>> {
    (0..array.len(env)?)
        .map(|i| {
            let image = array.get_element(env, i)?;
            env.convert_byte_array(&image)
        })
        .collect()
}

/// Defines a method of `Native`. A failure is logged and gives Kotlin the default value.
macro_rules! native {
    ($name:ident($env:ident $(, $arg:ident: $ty:ty)*) $body:block) => {
        native!($name($env $(, $arg: $ty)*) -> () $body);
    };
    ($name:ident($env:ident $(, $arg:ident: $ty:ty)*) -> $ret:ty $body:block) => {
        #[unsafe(no_mangle)]
        pub extern "system" fn $name<'l>(mut unowned: EnvUnowned<'l>, _this: JObject<'l> $(, $arg: $ty)*) -> $ret {
            unowned.with_env(|$env| -> Call<$ret> { $body }).resolve::<LogErrorAndDefault>()
        }
    };
}

/// Hands an event to the engine. Before `start` there is nothing to tell.
fn tell(event: Event) -> Call<()> {
    if let Some(engine) = ENGINE.get() {
        engine.send(event);
    }
    Ok(())
}

native!(Java_org_openbridge_app_Native_start(env, files: JString<'l>, databases: JString<'l>, legacy: JString<'l>, phone: JString<'l>) {
    if ENGINE.get().is_some() {
        return Ok(());
    }
    android_logger::init_once(android_logger::Config::default().with_tag("OpenBridge").with_max_level(log::LevelFilter::Info));
    let class = env.find_class(jni_str!("org/openbridge/app/Platform"))?;
    let _ = CLASS.set(env.new_global_ref(class)?);
    let read = |s: &JString| text(env, s).map(Option::unwrap_or_default);
    let (files, databases, legacy, phone) = (read(&files)?, read(&databases)?, read(&legacy)?, read(&phone)?);
    match Engine::start(Arc::new(Android), files.as_ref(), databases.as_ref(), &legacy, serde_json::from_str(&phone).unwrap_or_default()) {
        Ok(engine) => {
            ui::follow(&engine);
            let _ = ENGINE.set(engine);
        }
        Err(e) => log::error!("OpenBridge cannot start: {e}"),
    }
    Ok(())
});

native!(Java_org_openbridge_app_Native_resume(_env) { tell(Event::Resume) });
native!(Java_org_openbridge_app_Native_serviceUp(_env) { tell(Event::ServiceUp) });
native!(Java_org_openbridge_app_Native_serviceFailed(env, message: JString<'l>) {
    tell(Event::ServiceFailed(text(env, &message)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_serviceGone(_env) { tell(Event::ServiceGone) });
native!(Java_org_openbridge_app_Native_networkChanged(_env, kind: jint, metered: jboolean) {
    tell(Event::Network(kind, metered))
});
native!(Java_org_openbridge_app_Native_bluetoothChanged(_env, on: jboolean) { tell(Event::Bluetooth(on)) });
native!(Java_org_openbridge_app_Native_permissionsChanged(_env) { tell(Event::PermissionsChanged) });
native!(Java_org_openbridge_app_Native_unlocked(_env) { tell(Event::Unlocked) });
native!(Java_org_openbridge_app_Native_windowVisible(_env, visible: jboolean) { tell(Event::Window(visible)) });
native!(Java_org_openbridge_app_Native_safeArea(_env, top: jint, bottom: jint) {
    ui::safe_area(top.max(0) as u32, bottom.max(0) as u32);
    Ok(())
});
native!(Java_org_openbridge_app_Native_themeChanged(_env) {
    ui::theme_changed();
    Ok(())
});
native!(Java_org_openbridge_app_Native_back(_env) -> jboolean { Ok(ui::back()) });
native!(Java_org_openbridge_app_Native_framesDrawn(_env) -> jboolean { Ok(ui::frames_drawn()) });

native!(Java_org_openbridge_app_Native_wantsNotification(env, package: JString<'l>, flags: jint, template: JString<'l>, category: JString<'l>) -> jboolean {
    let (package, template, category) = (text(env, &package)?.unwrap_or_default(), text(env, &template)?, text(env, &category)?);
    Ok(ENGINE.get().is_some_and(|e| e.wants_notification(&package, flags, template.as_deref(), category.as_deref())))
});
native!(Java_org_openbridge_app_Native_listenerConnected(env, list: JString<'l>, pictures: JObjectArray<'l, JByteArray<'l>>) {
    let (list, pictures) = (text(env, &list)?.unwrap_or_default(), images(env, &pictures)?);
    tell(Event::ListenerConnected(list, pictures))
});
native!(Java_org_openbridge_app_Native_listenerGone(_env) { tell(Event::ListenerGone) });
native!(Java_org_openbridge_app_Native_notificationPosted(env, notification: JString<'l>, pictures: JObjectArray<'l, JByteArray<'l>>) {
    let (notification, pictures) = (text(env, &notification)?.unwrap_or_default(), images(env, &pictures)?);
    tell(Event::NotificationPosted(notification, pictures))
});
native!(Java_org_openbridge_app_Native_notificationRemoved(env, notification: JString<'l>) {
    tell(Event::NotificationRemoved(text(env, &notification)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_mediaChanged(_env) { tell(Event::MediaChanged) });
native!(Java_org_openbridge_app_Native_audioChanged(_env, outputs: jboolean) { tell(Event::AudioChanged(outputs)) });
native!(Java_org_openbridge_app_Native_bondedChanged(_env) { tell(Event::BondedChanged) });
native!(Java_org_openbridge_app_Native_deviceNear(env, address: JString<'l>) {
    tell(Event::Near(text(env, &address)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_diagnostic(env, line: JString<'l>) {
    tell(Event::Diagnostic(text(env, &line)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_keyMissing(env, address: JString<'l>) {
    tell(Event::KeyMissing(text(env, &address)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_scanResult(env, address: JString<'l>, name: JString<'l>, rssi: jint, record: JByteArray<'l>) {
    let record = env.convert_byte_array(&record)?;
    tell(Event::Heard { address: text(env, &address)?.unwrap_or_default(), name: text(env, &name)?, rssi, record })
});
native!(Java_org_openbridge_app_Native_scanFailed(env, message: JString<'l>) {
    tell(Event::ScanFailed(text(env, &message)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_watchHeard(env, address: JString<'l>, name: JString<'l>, rssi: jint, record: JByteArray<'l>) {
    let record = env.convert_byte_array(&record)?;
    tell(Event::WatchHeard { address: text(env, &address)?.unwrap_or_default(), name: text(env, &name)?, rssi, record })
});
native!(Java_org_openbridge_app_Native_watchListenFailed(env, message: JString<'l>) {
    tell(Event::ListenFailed(text(env, &message)?.unwrap_or_default()))
});
native!(Java_org_openbridge_app_Native_woken(_env) { tell(Event::Woken) });
native!(Java_org_openbridge_app_Native_gattEvent(env, event: JString<'l>, _status: jint, data: JByteArray<'l>) {
    let data = if data.is_null() { Vec::new() } else { env.convert_byte_array(&data)? };
    tell(Event::Gatt(text(env, &event)?.unwrap_or_default(), data))
});
native!(Java_org_openbridge_app_Native_healthPermissionsAnswered(_env, granted: jint) { tell(Event::HealthAnswered(granted)) });

/// `android-activity` calls this on a thread of its own for each window. The engine does not depend on
/// it: a window may come and go while the service keeps the process.
#[unsafe(no_mangle)]
fn android_main(app: slint::android::AndroidApp) {
    if let Err(e) = slint::android::init(app) {
        log::error!("Slint: {e}");
        return;
    }
    let Some(engine) = ENGINE.get() else {
        log::error!("the window came before the app started");
        return;
    };
    if let Err(e) = ui::run(engine) {
        log::error!("the window stopped: {e}");
    }
}
