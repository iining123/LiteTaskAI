import logging
from contextlib import asynccontextmanager
from uuid import uuid4

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from redis.exceptions import RedisError
from sqlalchemy.exc import SQLAlchemyError
from starlette.exceptions import HTTPException

from billing_service.api import router
from billing_service.container import build_container
from billing_service.errors import BillingError
from billing_service.quota.api import router as quota_router
from billing_service.settings import Settings
from billing_service.settlement.api import router as settlement_router


def create_app(container=None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app):
        if container is not None:
            app.state.container = container
            yield
            return
        settings = Settings()
        logging.basicConfig(level=settings.log_level)
        runtime = build_container(settings)
        app.state.container = runtime
        try:
            await runtime.start()
            yield
        finally:
            await runtime.close()

    app = FastAPI(title="LiteTask Billing", lifespan=lifespan)
    if container is not None:
        app.state.container = container

    @app.middleware("http")
    async def trace(request: Request, call_next):
        supplied = request.headers.get("X-Trace-Id", "")
        request.state.trace_id = supplied if supplied and len(supplied) <= 128 else str(uuid4())
        try:
            response = await call_next(request)
        except Exception as error:
            logging.getLogger(__name__).error("Billing request failed type=%s", type(error).__name__)
            response = await billing_error(
                request, BillingError(50001, "The request could not be completed.")
            )
        response.headers["X-Trace-Id"] = request.state.trace_id
        return response

    @app.exception_handler(BillingError)
    async def billing_error(request: Request, error: BillingError):
        return JSONResponse(
            {
                "code": error.code,
                "message": error.message,
                "data": error.data,
                "traceId": request.state.trace_id,
            },
            status_code=error.status,
        )

    @app.exception_handler(RequestValidationError)
    async def validation_error(request: Request, error: RequestValidationError):
        fields = [
            {"path": ".".join(str(part) for part in item["loc"][1:]), "problem": item["msg"]}
            for item in error.errors()
        ]
        return await billing_error(
            request, BillingError(40001, "Request validation failed.", {"fields": fields})
        )

    @app.exception_handler(HTTPException)
    async def http_error(request: Request, error: HTTPException):
        if error.status_code in (400, 422):
            return await billing_error(
                request,
                BillingError(
                    40001,
                    "Request validation failed.",
                    {"fields": [{"path": "body", "problem": "must contain a valid request body"}]},
                ),
            )
        return await billing_error(request, BillingError(error.status_code * 100, "HTTP request rejected."))

    @app.exception_handler(RedisError)
    @app.exception_handler(SQLAlchemyError)
    @app.exception_handler(TimeoutError)
    async def dependency_error(request: Request, error: Exception):
        logging.getLogger(__name__).error("Billing dependency unavailable type=%s", type(error).__name__)
        return await billing_error(request, BillingError(50301, "Billing storage is unavailable."))

    app.include_router(router)
    app.include_router(quota_router)
    app.include_router(settlement_router)
    return app


app = create_app()
