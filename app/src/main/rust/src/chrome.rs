// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

//! Chrome on a Mac, like `impersonate="chrome"` of curl_cffi. wreq-util has the same
//! profile, but brings every other browser and three compressors along.

use brotli_decompressor::BrotliDecompress;
use wreq::header::{HeaderMap, HeaderValue};
use wreq::http2::{
    Http2Options, PseudoId, PseudoOrder, SettingId, SettingsOrder, StreamDependency,
    StreamId,
};
use wreq::tls::compress::{CertificateCompressionAlgorithm, CertificateCompressor, Codec};
use wreq::tls::{AlpsProtocol, TlsOptions, TlsVersion};
use wreq::{Emulation, Group};

const CIPHERS: &str = "TLS_AES_128_GCM_SHA256:TLS_AES_256_GCM_SHA384:\
    TLS_CHACHA20_POLY1305_SHA256:TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256:\
    TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256:TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384:\
    TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384:\
    TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256:\
    TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256:TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA:\
    TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA:TLS_RSA_WITH_AES_128_GCM_SHA256:\
    TLS_RSA_WITH_AES_256_GCM_SHA384:TLS_RSA_WITH_AES_128_CBC_SHA:\
    TLS_RSA_WITH_AES_256_CBC_SHA";
const SIGNATURES: &str = "ecdsa_secp256r1_sha256:rsa_pss_rsae_sha256:rsa_pkcs1_sha256:\
    ecdsa_secp384r1_sha384:rsa_pss_rsae_sha384:rsa_pkcs1_sha384:rsa_pss_rsae_sha512:\
    rsa_pkcs1_sha512";
const HEADERS: [(&str, &str); 13] = [
    (
        "sec-ch-ua",
        r#""Chromium";v="148", "Google Chrome";v="148", "Not/A)Brand";v="99""#,
    ),
    ("sec-ch-ua-mobile", "?0"),
    ("sec-ch-ua-platform", r#""macOS""#),
    ("upgrade-insecure-requests", "1"),
    (
        "user-agent",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 \
         (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36",
    ),
    (
        "accept",
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,\
         image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
    ),
    ("sec-fetch-site", "none"),
    ("sec-fetch-mode", "navigate"),
    ("sec-fetch-user", "?1"),
    ("sec-fetch-dest", "document"),
    ("accept-encoding", "gzip, deflate, br, zstd"),
    ("accept-language", "en-US,en;q=0.9"),
    ("priority", "u=0, i"),
];

#[derive(Debug)]
struct Brotli;

impl CertificateCompressor for Brotli {
    /// Only for client certificates, which Shelf never sends.
    fn compress(&self) -> Codec {
        Codec::Pointer(|_, _| Err(std::io::ErrorKind::Unsupported.into()))
    }

    fn decompress(&self) -> Codec {
        Codec::Pointer(|mut input, mut output| BrotliDecompress(&mut input, &mut output))
    }

    fn algorithm(&self) -> CertificateCompressionAlgorithm {
        CertificateCompressionAlgorithm::BROTLI
    }
}

pub fn emulation() -> Emulation {
    let headers = HEADERS
        .map(|(name, value)| (name.parse().unwrap(), HeaderValue::from_static(value)));
    Emulation::builder()
        .tls_options(tls())
        .http2_options(http2())
        .headers(HeaderMap::from_iter(headers))
        .build(Group::new("chrome"))
}

fn tls() -> TlsOptions {
    const COMPRESSORS: &[&dyn CertificateCompressor] = &[&Brotli];
    TlsOptions::builder()
        .grease_enabled(true)
        .enable_ocsp_stapling(true)
        .enable_signed_cert_timestamps(true)
        .curves_list("X25519MLKEM768:X25519:P-256:P-384")
        .sigalgs_list(SIGNATURES)
        .cipher_list(CIPHERS)
        .min_tls_version(TlsVersion::TLS_1_2)
        .max_tls_version(TlsVersion::TLS_1_3)
        .permute_extensions(true)
        .pre_shared_key(true)
        .enable_ech_grease(true)
        .alps_protocols([AlpsProtocol::HTTP2])
        .alps_use_new_codepoint(true)
        .aes_hw_override(true)
        .certificate_compressors(COMPRESSORS)
        .build()
}

fn http2() -> Http2Options {
    let pseudo = [
        PseudoId::Method,
        PseudoId::Authority,
        PseudoId::Scheme,
        PseudoId::Path,
    ];
    let settings = [
        SettingId::HeaderTableSize,
        SettingId::EnablePush,
        SettingId::MaxConcurrentStreams,
        SettingId::InitialWindowSize,
        SettingId::MaxFrameSize,
        SettingId::MaxHeaderListSize,
        SettingId::EnableConnectProtocol,
        SettingId::NoRfc7540Priorities,
    ];
    Http2Options::builder()
        .initial_window_size(6291456)
        .initial_connection_window_size(15728640)
        .max_header_list_size(262144)
        .header_table_size(65536)
        .headers_stream_dependency(StreamDependency::new(StreamId::zero(), 255, true))
        .headers_pseudo_order(PseudoOrder::builder().extend(pseudo).build())
        .settings_order(SettingsOrder::builder().extend(settings).build())
        .enable_push(false)
        .build()
}
