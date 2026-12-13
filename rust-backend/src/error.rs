use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde_json::{json, Value};

/// FastAPI-compatible error: `{"detail": <message or validation list>}`.
#[derive(Debug)]
pub struct ApiError {
    pub status: StatusCode,
    pub detail: Value,
}

impl ApiError {
    pub fn new(status: StatusCode, message: &str) -> Self {
        Self {
            status,
            detail: Value::String(message.to_owned()),
        }
    }

    pub fn unauthorized() -> Self {
        Self::new(StatusCode::UNAUTHORIZED, "Unauthorized")
    }

    pub fn bad_gateway(message: &str) -> Self {
        Self::new(StatusCode::BAD_GATEWAY, message)
    }

    pub fn unprocessable(message: &str) -> Self {
        Self::new(StatusCode::UNPROCESSABLE_ENTITY, message)
    }

    /// FastAPI `RequestValidationError` for a `uuid.UUID` path parameter.
    /// Pydantic uses the Rust `uuid` crate, so its error text matches ours.
    pub fn invalid_path_uuid(input: &str, error: &uuid::Error) -> Self {
        let error = error.to_string();
        Self {
            status: StatusCode::UNPROCESSABLE_ENTITY,
            detail: json!([{
                "type": "uuid_parsing",
                "loc": ["path", "identifier"],
                "msg": format!("Input should be a valid UUID, {error}"),
                "input": input,
                "ctx": {"error": error},
            }]),
        }
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (self.status, Json(json!({ "detail": self.detail }))).into_response()
    }
}
