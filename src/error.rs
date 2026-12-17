use thiserror::Error;

#[derive(Debug, Error)]
pub enum Error {
    #[error("AdMob error: {0}")]
    Admob(String),

    #[error("Not available on this platform")]
    Unsupported,

    #[error("AdMob is not initialized")]
    NotInitialized,

    #[error("UMP consent not yet obtained; call show_privacy_options first")]
    ConsentRequired,

    #[error(transparent)]
    Tauri(#[from] tauri::Error),

    #[cfg(mobile)]
    #[error("Plugin invoke error: {0}")]
    PluginInvoke(#[from] tauri::plugin::mobile::PluginInvokeError),
}

/// Convenience type alias for plugin results.
pub type Result<T> = std::result::Result<T, Error>;

impl serde::Serialize for Error {
    fn serialize<S>(&self, serializer: S) -> std::result::Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        serializer.serialize_str(&self.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn error_display_messages() {
        assert_eq!(
            Error::Admob("failed to load".into()).to_string(),
            "AdMob error: failed to load"
        );
        assert_eq!(
            Error::Unsupported.to_string(),
            "Not available on this platform"
        );
        assert_eq!(Error::NotInitialized.to_string(), "AdMob is not initialized");
        assert_eq!(
            Error::ConsentRequired.to_string(),
            "UMP consent not yet obtained; call show_privacy_options first"
        );
    }

    #[test]
    fn error_serializes_as_display_string() {
        let serialized =
            serde_json::to_string(&Error::Unsupported).expect("Error should serialize");
        assert_eq!(serialized, "\"Not available on this platform\"");

        let admob_serialized = serde_json::to_string(&Error::Admob("network timeout".into()))
            .expect("Error::Admob should serialize");
        assert_eq!(admob_serialized, "\"AdMob error: network timeout\"");
    }
}
