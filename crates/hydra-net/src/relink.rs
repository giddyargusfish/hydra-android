// Copyright (C) 2026 HydraNG contributors
// SPDX-License-Identifier: MIT OR Apache-2.0

//! Replacing a download's address without losing what is already on disk.
//!
//! Signed CDN links, one-time mirror tokens and "click here to download" pages
//! all hand out an address that stops working long before a large file has
//! finished. The bytes already fetched are still good; only the address went
//! stale. Starting over wastes them, and blindly swapping in whatever new link
//! the user pastes risks splicing two different files into one.
//!
//! This module holds the two pure decisions behind a safe swap:
//!
//! * [`is_expired_status`] / [`looks_expired`]: is a failure the address going
//!   stale (fixable with a fresh link) rather than the network or the file?
//! * [`check_replacement`]: does the object behind a candidate address prove it
//!   is the same object the partial data belongs to?
//!
//! The rule for the second is deliberately strict. A replacement is accepted
//! only when the candidate's size equals the recorded size, and, for each
//! validator the original carried (`ETag`, `Last-Modified`), the candidate
//! carries the same one. A validator the original never had is not required,
//! because nothing can be compared against it; a validator the original had and
//! the candidate lacks is a rejection, because "can't tell" must not be read as
//! "same".

use std::fmt;

/// What identifies one remote object well enough to splice bytes across two
/// addresses for it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Fingerprint {
    /// `Content-Length` of the whole object (from a `200`, or the total in a
    /// `206`'s `Content-Range`). `None` when the server did not say.
    pub size: Option<u64>,
    /// The `ETag`, verbatim, including any `W/` prefix.
    pub etag: Option<String>,
    /// `Last-Modified`, verbatim.
    pub last_modified: Option<String>,
}

impl Fingerprint {
    /// Read a fingerprint from a probe of the object.
    ///
    /// The probe folds `Last-Modified` into its `validator` when there is no
    /// `ETag`; this undoes that, so the two are compared separately.
    pub fn from_probe(p: &crate::Probe) -> Self {
        let size = (p.status < 300 && p.size > 0).then_some(p.size);
        let last_modified = p.last_modified.clone().filter(|v| !v.trim().is_empty());
        let etag = p
            .validator
            .clone()
            .filter(|v| !v.trim().is_empty())
            .filter(|v| last_modified.as_deref() != Some(v.as_str()) || looks_like_etag(v));
        Self {
            size,
            etag,
            last_modified,
        }
    }

    /// True when there is nothing at all to compare.
    pub fn is_empty(&self) -> bool {
        self.size.is_none() && self.etag.is_none() && self.last_modified.is_none()
    }
}

/// An `ETag` is a quoted string, optionally prefixed `W/`. An HTTP date never
/// is, which is how a validator that happens to equal `Last-Modified` is told
/// apart from a real entity tag.
fn looks_like_etag(v: &str) -> bool {
    let v = v.trim();
    let v = v.strip_prefix("W/").unwrap_or(v);
    v.len() >= 2 && v.starts_with('"') && v.ends_with('"')
}

/// Why a candidate address was refused.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Mismatch {
    /// The object's size was never learned, so there is nothing that makes the
    /// candidate provably the same object, and data is already on disk.
    UnknownOriginalSize,
    /// The candidate did not state its size.
    MissingSize {
        /// The size the partial data was recorded against.
        expected: u64,
    },
    /// The candidate is a different size.
    Size {
        /// The size the partial data was recorded against.
        expected: u64,
        /// The size the candidate reported.
        found: u64,
    },
    /// The original had an `ETag` and the candidate has none.
    MissingEtag {
        /// The original's tag.
        expected: String,
    },
    /// Both have an `ETag`, and they differ.
    Etag {
        /// The original's tag.
        expected: String,
        /// The candidate's tag.
        found: String,
    },
    /// The original had a `Last-Modified` and the candidate has none.
    MissingLastModified {
        /// The original's date.
        expected: String,
    },
    /// Both have a `Last-Modified`, and they differ.
    LastModified {
        /// The original's date.
        expected: String,
        /// The candidate's date.
        found: String,
    },
}

impl fmt::Display for Mismatch {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Mismatch::UnknownOriginalSize => write!(
                f,
                "the original size was never learned, so the new link cannot be proven to be the same file"
            ),
            Mismatch::MissingSize { expected } => write!(
                f,
                "the new link does not state a size; the partial file is {expected} bytes"
            ),
            Mismatch::Size { expected, found } => write!(
                f,
                "the new link serves {found} bytes, but the partial file belongs to a {expected}-byte file"
            ),
            Mismatch::MissingEtag { expected } => write!(
                f,
                "the new link sends no ETag, but the original had {expected}"
            ),
            Mismatch::Etag { expected, found } => write!(
                f,
                "the new link's ETag {found} differs from the original {expected}"
            ),
            Mismatch::MissingLastModified { expected } => write!(
                f,
                "the new link sends no Last-Modified, but the original had {expected:?}"
            ),
            Mismatch::LastModified { expected, found } => write!(
                f,
                "the new link was last modified {found:?}, the original {expected:?}"
            ),
        }
    }
}

impl std::error::Error for Mismatch {}

/// Compare two entity tags. The weak marker is ignored: a CDN that serves the
/// same object from a different edge commonly re-marks a strong tag as weak
/// (compression on the way through), and the tag's opaque part is what names
/// the object.
fn same_etag(a: &str, b: &str) -> bool {
    fn opaque(s: &str) -> &str {
        let s = s.trim();
        s.strip_prefix("W/").unwrap_or(s)
    }
    opaque(a) == opaque(b)
}

/// Compare two `Last-Modified` values. Exact match after trimming; HTTP dates
/// have one canonical form (IMF-fixdate), and a server that changes the
/// spelling of its own date has changed something.
fn same_date(a: &str, b: &str) -> bool {
    a.trim() == b.trim()
}

/// Decide whether `candidate` may replace the address `original` was recorded
/// against.
///
/// `has_partial_data` says whether any bytes are on disk. With none there is
/// nothing to protect, so an original whose size was never learned does not
/// block the swap; with data held, an unknown original size does.
pub fn check_replacement(
    original: &Fingerprint,
    candidate: &Fingerprint,
    has_partial_data: bool,
) -> Result<(), Mismatch> {
    match (original.size, candidate.size) {
        (Some(expected), Some(found)) if expected != found => {
            return Err(Mismatch::Size { expected, found })
        }
        (Some(expected), None) => return Err(Mismatch::MissingSize { expected }),
        (None, _) if has_partial_data => return Err(Mismatch::UnknownOriginalSize),
        _ => {}
    }
    if let Some(expected) = &original.etag {
        match &candidate.etag {
            None => {
                return Err(Mismatch::MissingEtag {
                    expected: expected.clone(),
                })
            }
            Some(found) if !same_etag(expected, found) => {
                return Err(Mismatch::Etag {
                    expected: expected.clone(),
                    found: found.clone(),
                })
            }
            Some(_) => {}
        }
    }
    if let Some(expected) = &original.last_modified {
        match &candidate.last_modified {
            None => {
                return Err(Mismatch::MissingLastModified {
                    expected: expected.clone(),
                })
            }
            Some(found) if !same_date(expected, found) => {
                return Err(Mismatch::LastModified {
                    expected: expected.clone(),
                    found: found.clone(),
                })
            }
            Some(_) => {}
        }
    }
    Ok(())
}

/// HTTP statuses that mean "this address no longer admits you" rather than
/// "the network failed" or "the file is gone".
///
/// `403` is what S3, CloudFront, GCS and most token-signing CDNs answer once a
/// signature's window has passed; `410 Gone` is what link-sharing services use
/// for a revoked or used-up link. `401` and `404` are left out: they far more
/// often mean a missing login or a wrong path, and a fresh link would not help.
pub fn is_expired_status(status: u16) -> bool {
    matches!(status, 403 | 410)
}

/// Whether a server's own explanation reads as an expired or revoked link.
///
/// Used to widen [`is_expired_status`] to statuses like `400` or `401`, which
/// some object stores use for an expired signature with a body that says so.
pub fn looks_expired(detail: &str) -> bool {
    let d = detail.to_ascii_lowercase();
    [
        "expired",
        "expires",
        "signature",
        "token",
        "link is no longer",
        "no longer available",
        "revoked",
    ]
    .iter()
    .any(|needle| d.contains(needle))
}

/// Classify a refusal: `true` when a fresh address is the likely fix.
pub fn is_expired(status: u16, detail: Option<&str>) -> bool {
    is_expired_status(status)
        || ((400..500).contains(&status)
            && status != 404
            && status != 408
            && status != 429
            && detail.is_some_and(looks_expired))
}

/// A response status carried through an `io::Error`, so a caller several
/// layers up can tell *which* status ended a transfer without parsing a
/// message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StatusError {
    /// The HTTP status.
    pub status: u16,
    /// Human-readable text; also what `Display` prints.
    pub message: String,
}

impl fmt::Display for StatusError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for StatusError {}

/// The HTTP status an `io::Error` carries, if it was built from a
/// [`StatusError`].
pub fn status_of(e: &std::io::Error) -> Option<u16> {
    e.get_ref()
        .and_then(|inner| inner.downcast_ref::<StatusError>())
        .map(|s| s.status)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fp(size: Option<u64>, etag: Option<&str>, lm: Option<&str>) -> Fingerprint {
        Fingerprint {
            size,
            etag: etag.map(str::to_string),
            last_modified: lm.map(str::to_string),
        }
    }

    const DATE: &str = "Tue, 29 Dec 2026 10:00:00 GMT";

    #[test]
    fn identical_object_is_accepted() {
        let a = fp(Some(1000), Some("\"abc\""), Some(DATE));
        assert_eq!(check_replacement(&a, &a.clone(), true), Ok(()));
    }

    #[test]
    fn size_mismatch_is_rejected() {
        let a = fp(Some(1000), Some("\"abc\""), None);
        let b = fp(Some(999), Some("\"abc\""), None);
        assert_eq!(
            check_replacement(&a, &b, true),
            Err(Mismatch::Size {
                expected: 1000,
                found: 999
            })
        );
    }

    #[test]
    fn missing_candidate_size_is_rejected() {
        let a = fp(Some(1000), None, None);
        let b = fp(None, None, None);
        assert_eq!(
            check_replacement(&a, &b, true),
            Err(Mismatch::MissingSize { expected: 1000 })
        );
    }

    #[test]
    fn etag_mismatch_is_rejected() {
        let a = fp(Some(10), Some("\"v1\""), None);
        let b = fp(Some(10), Some("\"v2\""), None);
        assert!(matches!(
            check_replacement(&a, &b, true),
            Err(Mismatch::Etag { .. })
        ));
    }

    #[test]
    fn weak_marker_alone_does_not_count_as_a_different_tag() {
        let a = fp(Some(10), Some("\"v1\""), None);
        let b = fp(Some(10), Some("W/\"v1\""), None);
        assert_eq!(check_replacement(&a, &b, true), Ok(()));
    }

    #[test]
    fn a_validator_the_original_had_must_be_present() {
        let a = fp(Some(10), Some("\"v1\""), Some(DATE));
        assert!(matches!(
            check_replacement(&a, &fp(Some(10), None, Some(DATE)), true),
            Err(Mismatch::MissingEtag { .. })
        ));
        assert!(matches!(
            check_replacement(&a, &fp(Some(10), Some("\"v1\""), None), true),
            Err(Mismatch::MissingLastModified { .. })
        ));
    }

    #[test]
    fn last_modified_mismatch_is_rejected() {
        let a = fp(Some(10), None, Some(DATE));
        let b = fp(Some(10), None, Some("Wed, 30 Dec 2026 10:00:00 GMT"));
        assert!(matches!(
            check_replacement(&a, &b, true),
            Err(Mismatch::LastModified { .. })
        ));
    }

    #[test]
    fn validators_the_original_never_had_are_not_required() {
        // Only the size is known: a matching size is all that can be checked.
        let a = fp(Some(10), None, None);
        let b = fp(Some(10), Some("\"new\""), Some(DATE));
        assert_eq!(check_replacement(&a, &b, true), Ok(()));
    }

    #[test]
    fn unknown_original_size_blocks_only_when_data_is_held() {
        let a = fp(None, None, None);
        let b = fp(Some(10), None, None);
        assert_eq!(
            check_replacement(&a, &b, true),
            Err(Mismatch::UnknownOriginalSize)
        );
        assert_eq!(check_replacement(&a, &b, false), Ok(()));
    }

    #[test]
    fn mismatch_messages_name_both_sides() {
        let m = Mismatch::Size {
            expected: 1000,
            found: 999,
        };
        let s = m.to_string();
        assert!(s.contains("1000") && s.contains("999"), "{s}");
    }

    #[test]
    fn expired_statuses() {
        assert!(is_expired(403, None));
        assert!(is_expired(410, None));
        assert!(!is_expired(404, None));
        assert!(!is_expired(500, None));
        assert!(!is_expired(429, Some("token bucket expired")));
        assert!(is_expired(400, Some("Request has expired")));
        assert!(is_expired(401, Some("Signature expired")));
        assert!(!is_expired(401, Some("Login required")));
    }

    #[test]
    fn status_survives_an_io_error() {
        let e = std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            StatusError {
                status: 403,
                message: "unexpected status 403 for a range request".into(),
            },
        );
        assert_eq!(status_of(&e), Some(403));
        assert!(e.to_string().contains("403"));
        assert_eq!(status_of(&std::io::Error::other("x")), None);
    }

    #[test]
    fn fingerprint_separates_etag_from_last_modified() {
        let p = crate::Probe {
            size: 42,
            status: 200,
            validator: Some(DATE.into()),
            last_modified: Some(DATE.into()),
            weak_validator: true,
            ..crate::Probe::default()
        };
        let f = Fingerprint::from_probe(&p);
        assert_eq!(f.size, Some(42));
        assert_eq!(f.etag, None, "a Last-Modified fallback is not an ETag");
        assert_eq!(f.last_modified.as_deref(), Some(DATE));

        let p = crate::Probe {
            size: 42,
            status: 200,
            validator: Some("\"t\"".into()),
            last_modified: Some(DATE.into()),
            ..crate::Probe::default()
        };
        let f = Fingerprint::from_probe(&p);
        assert_eq!(f.etag.as_deref(), Some("\"t\""));
    }
}
