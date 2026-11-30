"""Главная (этап 8): чарты Sonar — `GET /charts` (`sonar/charts.py`)."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request

from .. import charts
from ..sessions import Session
from .deps import session

router = APIRouter()


@router.get("/charts")
async def get_charts(request: Request, s: Session = Depends(session)):
    return charts.cached(request.app.state.con)
