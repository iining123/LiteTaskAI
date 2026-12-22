from fastapi import APIRouter

router = APIRouter(tags=["health"])


@router.get("/health")
async def health() -> dict[str, str]:
    """供 compose healthcheck 和 Nacos 使用，不经过 Gateway。"""
    return {"status": "UP"}
