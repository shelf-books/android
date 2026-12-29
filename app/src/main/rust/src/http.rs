// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

//! Every request of the app. Kotlin follows redirects itself, so that it can decide
//! again on every hop which headers a host may see.

use std::collections::HashMap;
use std::future::Future;
use std::sync::{Arc, LazyLock, Mutex, OnceLock};
use std::time::Duration;

use futures_util::StreamExt;
use futures_util::stream::BoxStream;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::strings::JNIString;
use jni::sys::{jint, jlong};
use jni::{Env, EnvUnowned};
use serde::{Deserialize, Serialize};
use tokio::runtime::Runtime;
use tokio_util::sync::CancellationToken;
use wreq::cookie::Jar;
use wreq::tls::trust::CertStore;
use wreq::{Client, Method, Proxy, redirect};

type Result<T> = std::result::Result<T, Error>;
type Body = BoxStream<'static, wreq::Result<bytes::Bytes>>;

static RUNTIME: LazyLock<Runtime> =
    LazyLock::new(|| Runtime::new().expect("cannot start the network threads"));
static ROOTS: OnceLock<CertStore> = OnceLock::new();
static VERIFIED: LazyLock<Client> = LazyLock::new(|| client(true));
static UNVERIFIED: LazyLock<Client> = LazyLock::new(|| client(false));
static JARS: LazyLock<Mutex<HashMap<String, Arc<Jar>>>> = LazyLock::new(Default::default);
static CALLS: LazyLock<Mutex<HashMap<jlong, Arc<Call>>>> = LazyLock::new(Default::default);

#[derive(Debug, thiserror::Error)]
enum Error {
    #[error(transparent)]
    Java(#[from] jni::errors::Error),
    #[error("{}", causes(.0))]
    Http(#[from] wreq::Error),
    #[error("invalid request: {0}")]
    Request(String),
    #[error("closed")]
    Closed,
}

impl Error {
    fn class(&self) -> &'static str {
        match self {
            Error::Http(error) if error.is_timeout() => "java/net/SocketTimeoutException",
            Error::Http(error) if error.is_dns() => "java/net/UnknownHostException",
            Error::Http(error) if is_rejected(error) => "javax/net/ssl/SSLException",
            Error::Http(error) if error.is_connect() => "java/net/ConnectException",
            Error::Http(error) if error.is_connection_reset() => {
                "java/net/SocketException"
            }
            _ => "java/io/IOException",
        }
    }
}

/// wreq counts a bad certificate as a failure to connect, like being offline.
fn is_rejected(error: &wreq::Error) -> bool {
    error.is_tls() || causes(error).contains("CERTIFICATE_VERIFY_FAILED")
}

fn causes(error: &wreq::Error) -> String {
    let mut text = error.to_string();
    let mut cause = std::error::Error::source(error);
    while let Some(error) = cause {
        let next = error.to_string();
        if !text.contains(&next) {
            text = format!("{text}: {next}");
        }
        cause = error.source();
    }
    text
}

#[derive(Default)]
struct Call {
    cancelled: CancellationToken,
    body: tokio::sync::Mutex<Option<(Body, bytes::Bytes)>>,
}

impl Call {
    fn run<T>(&self, work: impl Future<Output = Result<T>>) -> Result<T> {
        RUNTIME.block_on(async {
            tokio::select! {
                _ = self.cancelled.cancelled() => Err(Error::Closed),
                result = work => result,
            }
        })
    }

    async fn read(&self, limit: usize) -> Result<bytes::Bytes> {
        let mut body = self.body.lock().await;
        let (stream, rest) = body.as_mut().ok_or(Error::Closed)?;
        while rest.is_empty() {
            match stream.next().await {
                Some(chunk) => *rest = chunk?,
                None => break,
            }
        }
        Ok(rest.split_to(limit.min(rest.len())))
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    url: String,
    method: String,
    headers: HashMap<String, String>,
    /// Requests that name the same session share its cookies.
    session: Option<String>,
    cookies: HashMap<String, String>,
    /// Only for this request, and stronger than those of the session.
    extra_cookies: HashMap<String, String>,
    chrome: bool,
    verify: bool,
    proxy: Option<String>,
    timeout_seconds: Option<u64>,
    read_timeout_seconds: u64,
}

#[derive(Serialize)]
struct Head {
    url: String,
    code: u16,
    headers: Vec<(String, String)>,
    length: Option<u64>,
}

fn client(verify: bool) -> Client {
    let builder = Client::builder()
        .connect_timeout(Duration::from_secs(15))
        .redirect(redirect::Policy::none())
        .tls_cert_verification(verify)
        .tls_verify_hostname(verify);
    let builder = match ROOTS.get() {
        Some(roots) => builder.tls_cert_store(roots.clone()),
        None => builder,
    };
    builder.build().expect("cannot create the HTTP client")
}

async fn send(call: &Call, request: Request, body: Option<Vec<u8>>) -> Result<Head> {
    let client = if request.verify { &VERIFIED } else { &UNVERIFIED };
    let method = Method::from_bytes(request.method.as_bytes())
        .map_err(|error| Error::Request(error.to_string()))?;
    let mut builder = client
        .request(method, &request.url)
        .read_timeout(Duration::from_secs(request.read_timeout_seconds));
    if request.chrome {
        builder = builder.emulation(crate::chrome::emulation());
    }
    for (name, value) in &request.headers {
        builder = builder.header(name, value);
    }
    let mut sent = request.extra_cookies;
    if let Some(session) = request.session {
        let jar = JARS.lock().unwrap().entry(session).or_default().clone();
        let known: Vec<_> = jar.matches(&request.url).collect();
        let is_new = |name: &str| known.iter().all(|cookie| cookie.name() != name);
        for (name, value) in request.cookies.iter().filter(|(name, _)| is_new(name)) {
            jar.add(format!("{name}={value}; Path=/"), &request.url);
        }
        // A Cookie header replaces those of the jar, so it has to name them, too.
        if !sent.is_empty() {
            for cookie in jar.matches(&request.url) {
                sent.entry(cookie.name().into()).or_insert(cookie.value().into());
            }
        }
        builder = builder.cookie_provider(jar);
    }
    if !sent.is_empty() {
        let pairs: Vec<_> =
            sent.iter().map(|(name, value)| format!("{name}={value}")).collect();
        builder = builder.header("cookie", pairs.join("; "));
    }
    if let Some(proxy) = request.proxy {
        builder = builder.proxy(Proxy::all(proxy)?);
    }
    if let Some(seconds) = request.timeout_seconds {
        builder = builder.timeout(Duration::from_secs(seconds));
    }
    if let Some(body) = body {
        builder = builder.body(body);
    }
    let response = builder.send().await?;
    let head = Head {
        url: response.uri().to_string(),
        code: response.status().as_u16(),
        headers: response
            .headers()
            .iter()
            .map(|(name, value)| {
                let value = String::from_utf8_lossy(value.as_bytes());
                (name.to_string(), value.into_owned())
            })
            .collect(),
        length: response.content_length(),
    };
    let stream = response.bytes_stream().boxed();
    *call.body.lock().await = Some((stream, bytes::Bytes::new()));
    Ok(head)
}

fn call(id: jlong) -> Result<Arc<Call>> {
    CALLS.lock().unwrap().get(&id).cloned().ok_or(Error::Closed)
}

fn close(id: jlong) {
    let call = CALLS.lock().unwrap().remove(&id);
    if let Some(call) = call {
        call.cancelled.cancel();
    }
}

fn thrown<T: Default>(env: &mut Env, result: Result<T>) -> jni::errors::Result<T> {
    let error = match result {
        Ok(value) => return Ok(value),
        Err(Error::Java(error)) => return Err(error),
        Err(error) => error,
    };
    env.throw_new(JNIString::from(error.class()), JNIString::from(error.to_string()))?;
    Ok(T::default())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeHttp_trust<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    certificates: JObjectArray<'a, JByteArray<'a>>,
) {
    env.with_env(|env| -> jni::errors::Result<()> {
        let mut roots = Vec::new();
        for index in 0..certificates.len(env)? {
            let certificate = certificates.get_element(env, index)?;
            roots.push(env.convert_byte_array(&certificate)?);
        }
        let store = CertStore::from_der_certs(&roots).map_err(Error::from);
        let store = store.map(|store| drop(ROOTS.set(store)));
        thrown(env, store)
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// Waits for the head of the answer, as JSON. `read` gives the body, `close` ends it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeHttp_send<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    id: jlong,
    request: JString<'a>,
    body: JByteArray<'a>,
) -> JString<'a> {
    env.with_env(|env| -> jni::errors::Result<_> {
        let request = request.try_to_string(env)?;
        let body = match body.is_null() {
            true => None,
            false => Some(env.convert_byte_array(&body)?),
        };
        let call = Arc::new(Call::default());
        CALLS.lock().unwrap().insert(id, call.clone());
        let head = serde_json::from_str(&request)
            .map_err(|error| Error::Request(error.to_string()))
            .and_then(|request| call.run(send(&call, request, body)))
            .map(|head| serde_json::to_string(&head).expect("a head is valid JSON"));
        if head.is_err() {
            close(id);
        }
        let head = thrown(env, head)?;
        if head.is_empty() {
            return Ok(JString::default());
        }
        env.new_string(head)
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// Waits for the next bytes and returns their number, or -1 at the end.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeHttp_read<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    id: jlong,
    buffer: JByteArray<'a>,
    offset: jint,
    length: jint,
) -> jint {
    env.with_env(|env| -> jni::errors::Result<_> {
        let read = call(id).and_then(|call| call.run(call.read(length as usize)));
        let bytes = thrown(env, read)?;
        if bytes.is_empty() {
            return Ok(-1);
        }
        let signed: Vec<i8> = bytes.iter().map(|byte| *byte as i8).collect();
        buffer.set_region(env, offset, &signed)?;
        Ok(signed.len() as jint)
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tn3w_shelf_data_NativeHttp_close<'a>(
    _env: EnvUnowned<'a>,
    _class: JClass<'a>,
    id: jlong,
) {
    close(id);
}
