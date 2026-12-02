//! ChatGPT account id extraction from a Codex JWT (never logged).

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use regex::Regex;
use serde_json::Value;
use thiserror::Error;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum AuthError {
    #[error("Codex token missing ChatGPT account (run codex login)")]
    MissingAccount,
    #[error("invalid ChatGPT account id")]
    InvalidAccount,
}

/// Decode `https://api.openai.com/auth.chatgpt_account_id` from a JWT access token.
pub fn chatgpt_account_id(jwt: &str) -> Result<String, AuthError> {
    let segment = jwt.split('.').nth(1).ok_or(AuthError::MissingAccount)?;
    let raw = URL_SAFE_NO_PAD
        .decode(segment)
        .or_else(|_| {
            // Some tokens include `=` padding.
            base64::engine::general_purpose::URL_SAFE.decode(segment.as_bytes())
        })
        .map_err(|_| AuthError::MissingAccount)?;
    let claims: Value = serde_json::from_slice(&raw).map_err(|_| AuthError::MissingAccount)?;
    let account = claims
        .get("https://api.openai.com/auth")
        .and_then(|a| a.get("chatgpt_account_id"))
        .and_then(|v| v.as_str())
        .ok_or(AuthError::MissingAccount)?;
    static RE: std::sync::OnceLock<Regex> = std::sync::OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"^[\w.:-]{1,128}$").expect("account id regex"));
    if !re.is_match(account) {
        return Err(AuthError::InvalidAccount);
    }
    Ok(account.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use base64::Engine;

    fn jwt_with_account(account: &str) -> String {
        let header = URL_SAFE_NO_PAD.encode(br#"{"alg":"none"}"#);
        let payload = URL_SAFE_NO_PAD.encode(
            format!(
                r#"{{"https://api.openai.com/auth":{{"chatgpt_account_id":"{account}"}}}}"#
            )
            .as_bytes(),
        );
        format!("{header}.{payload}.sig")
    }

    #[test]
    fn extracts_account() {
        assert_eq!(
            chatgpt_account_id(&jwt_with_account("abc-1")).unwrap(),
            "abc-1"
        );
    }

    #[test]
    fn rejects_bad_account() {
        assert_eq!(
            chatgpt_account_id(&jwt_with_account("bad account")).unwrap_err(),
            AuthError::InvalidAccount
        );
    }

    #[test]
    fn rejects_missing() {
        let header = URL_SAFE_NO_PAD.encode(br#"{"alg":"none"}"#);
        let payload = URL_SAFE_NO_PAD.encode(br#"{"sub":"x"}"#);
        let jwt = format!("{header}.{payload}.sig");
        assert_eq!(
            chatgpt_account_id(&jwt).unwrap_err(),
            AuthError::MissingAccount
        );
    }
}
