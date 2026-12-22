from uuid import NAMESPACE_URL, uuid4, uuid5

from ai_orchestrator.persistence.repositories.requests import RequestsRepository
from tests.test_admission_postgres import admission_args, database  # noqa: F401


async def test_persisted_request_matches_billing_identity(database):  # noqa: F811
    user, workspace, project, client = (uuid4() for _ in range(4))
    args = admission_args(user_id=user, workspace_id=workspace,
                          project_id=project, client_request_id=client)
    repo = RequestsRepository(database)
    first = await repo.admit(**args)
    assert first.request.id == uuid5(NAMESPACE_URL, f"{user}:{client}")
    again = await repo.admit(**args)
    assert not again.created
    assert again.request.id == first.request.id
