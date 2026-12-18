"""Optional artist starter preferences; authentication uses the existing Sonar account session."""
from fastapi import APIRouter, Depends, Request

from .. import onboarding_artists as gate
from ..events import Device
from .auth import body
from .deps import device
from .errors import ApiError

router = APIRouter(prefix="/onboarding/artists")


def _bad():
    return ApiError(400, "invalid_starter_artists", "Неверные данные стартового выбора артистов")


@router.get("")
async def get_artists(request: Request, dev: Device = Depends(device)):
    return gate.state(request.app.state.con, dev.user_id)


@router.put("/service")
async def confirm_service(request: Request, dev: Device = Depends(device)):
    data = await body(request)
    if set(data) != {"source", "connected", "expectedGeneration"}:
        raise _bad()
    try:
        return gate.service_changed(request.app.state.con, dev.user_id, data["source"], data["connected"], data["expectedGeneration"])
    except gate.ServiceChanged:
        raise ApiError(409, "starter_service_changed", "Подключенный сервис изменился. Обнови выбор артистов") from None
    except gate.InvalidSelection:
        raise _bad() from None


@router.put("")
async def choose_artists(request: Request, dev: Device = Depends(device)):
    data = await body(request)
    if "artists" not in data or set(data) - {"artists", "connectionGeneration"}:
        raise _bad()
    try:
        return gate.decide(request.app.state.con, dev.user_id, data["artists"], data.get("connectionGeneration"))
    except gate.InvalidSelection:
        raise _bad() from None
    except gate.ServiceChanged:
        raise ApiError(409, "starter_service_changed", "Подключенный сервис изменился. Обнови выбор артистов") from None


@router.delete("/{source}")
async def remove_artist(source: str, ref: str, request: Request, dev: Device = Depends(device)):
    try:
        return gate.remove(request.app.state.con, dev.user_id, source, ref)
    except gate.InvalidSelection:
        raise _bad() from None
