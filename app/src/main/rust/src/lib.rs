// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

mod chrome;
mod http;

use std::path::Path;

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject, JString};
use jni::sys::jlong;
use jni::{Env, EnvUnowned};
use sync::Sync;

type Result<T> = std::result::Result<T, Error>;

#[derive(Debug, thiserror::Error)]
enum Error {
    #[error(transparent)]
    Java(#[from] jni::errors::Error),
    #[error("cannot open sync: {0}")]
    Engine(String),
}

/// Called once per process. The engine it returns is never freed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeSyncEngine_open<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    context: JObject<'a>,
    directory: JString<'a>,
    name: JString<'a>,
) -> jlong {
    env.with_env(|env| open(env, &context, &directory, &name))
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeSyncEngine_call<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    engine: jlong,
    request: JString<'a>,
) -> JString<'a> {
    env.with_env(|env| -> jni::errors::Result<_> {
        // SAFETY: `open` returned this pointer and nothing frees it.
        let engine = unsafe { &*(engine as *const Sync) };
        let answer = engine.call(&request.try_to_string(env)?);
        env.new_string(answer)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

fn open(
    env: &mut Env,
    context: &JObject,
    directory: &JString,
    name: &JString,
) -> Result<jlong> {
    install_context(env, context)?;
    let directory = directory.try_to_string(env)?;
    let engine = Sync::open(Path::new(&directory), &name.try_to_string(env)?)
        .map_err(|error| Error::Engine(format!("{error:#}")))?;
    Ok(Box::into_raw(Box::new(engine)) as jlong)
}

#[cfg(not(target_os = "android"))]
fn install_context(_env: &mut Env, _context: &JObject) -> Result<()> {
    Ok(())
}

/// iroh asks Android for its DNS servers.
#[cfg(target_os = "android")]
fn install_context(env: &mut Env, context: &JObject) -> Result<()> {
    let context = env.new_global_ref(context)?.into_raw();
    let machine = env.get_java_vm()?.get_raw();
    // SAFETY: Both pointers stay valid until the process ends.
    unsafe {
        iroh::dns::install_android_jni_context(machine.cast(), context.cast());
    }
    Ok(())
}
