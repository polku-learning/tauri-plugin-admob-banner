use serde::Serialize;

/// Arguments for the `show_banner` mobile command.
/// Field names must match the native Kotlin `@InvokeArg` / Swift `Decodable` types (camelCase).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
#[cfg_attr(not(mobile), allow(dead_code))]
pub(crate) struct ShowBannerArgs {
    pub(crate) ad_unit_id: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn show_banner_args_serializes_as_camel_case() {
        let args = ShowBannerArgs {
            ad_unit_id: "ca-app-pub-3940256099942544/6300978111".to_string(),
        };
        let value = serde_json::to_value(&args).expect("ShowBannerArgs should serialize");
        assert_eq!(
            value,
            serde_json::json!({
                "adUnitId": "ca-app-pub-3940256099942544/6300978111"
            })
        );
    }

    #[test]
    fn show_banner_args_does_not_emit_snake_case_key() {
        let args = ShowBannerArgs {
            ad_unit_id: "test-unit".to_string(),
        };
        let json = serde_json::to_string(&args).expect("ShowBannerArgs should serialize to string");
        assert!(json.contains("\"adUnitId\""));
        assert!(!json.contains("ad_unit_id"));
    }
}
