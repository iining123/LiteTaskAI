"""错误响应沿用 demo 的 ApiResponse 格式：{code, message, data, traceId}。"""

import logging

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.core.tracing import current_trace_id

log = logging.getLogger(__name__)


def _body(code: int, message: str) -> dict:
    return {"code": code, "message": message, "data": None, "traceId": current_trace_id()}


def install_error_handlers(app: FastAPI) -> None:
    @app.exception_handler(AiError)
    async def _ai_error(_: Request, exc: AiError) -> JSONResponse:
        return JSONResponse(_body(exc.code, exc.message), status_code=exc.code.http_status)

    @app.exception_handler(RequestValidationError)
    async def _invalid(_: Request, exc: RequestValidationError) -> JSONResponse:
        return JSONResponse(_body(ErrorCode.INVALID_ARGUMENT, "Invalid request parameters."), status_code=400)

    @app.exception_handler(Exception)
    async def _unexpected(_: Request, exc: Exception) -> JSONResponse:
        log.exception("Unhandled exception")
        return JSONResponse(_body(ErrorCode.INTERNAL, "Internal server error."), status_code=500)
