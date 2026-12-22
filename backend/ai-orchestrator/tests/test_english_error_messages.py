from fastapi import FastAPI
from fastapi.testclient import TestClient
from ai_orchestrator.api.errors import install_error_handlers


def test_invalid_request_message_is_english():
    app = FastAPI()
    install_error_handlers(app)

    @app.get('/number')
    def number(value: int):
        return value

    response = TestClient(app).get('/number?value=invalid')
    assert response.status_code == 400
    assert response.json()['message'] == 'Invalid request parameters.'


def test_internal_error_message_is_english():
    app = FastAPI()
    install_error_handlers(app)

    @app.get('/failure')
    def failure():
        raise RuntimeError('test failure')

    response = TestClient(app, raise_server_exceptions=False).get('/failure')
    assert response.status_code == 500
    assert response.json()['message'] == 'Internal server error.'
