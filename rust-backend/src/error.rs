use axum::http::{header, StatusCode};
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

    /// Starlette's response to an unhandled exception: 500 with the plain
    /// text body "Internal Server Error" (`detail` is `Null` as a marker).
    pub fn internal() -> Self {
        Self {
            status: StatusCode::INTERNAL_SERVER_ERROR,
            detail: Value::Null,
        }
    }

    /// FastAPI `RequestValidationError` for query parameters, one entry per
    /// invalid parameter in declaration order.
    pub fn validation(errors: Vec<Value>) -> Self {
        Self {
            status: StatusCode::UNPROCESSABLE_ENTITY,
            detail: Value::Array(errors),
        }
    }

    /// One pydantic error entry for a query parameter (`kind` is
    /// `float`, `int` or `bool`).
    pub fn query_error(kind: &str, name: &str, input: &str) -> Value {
        let msg = match kind {
            "float" => "Input should be a valid number, unable to parse string as a number",
            "int" => "Input should be a valid integer, unable to parse string as an integer",
            _ => "Input should be a valid boolean, unable to interpret input",
        };
        json!({
            "type": format!("{kind}_parsing"),
            "loc": ["query", name],
            "msg": msg,
            "input": input,
        })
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
        if self.detail.is_null() {
            return (
                self.status,
                [(header::CONTENT_TYPE, "text/plain; charset=utf-8")],
                "Internal Server Error",
            )
                .into_response();
        }
        (self.status, Json(json!({ "detail": self.detail }))).into_response()
    }
}
