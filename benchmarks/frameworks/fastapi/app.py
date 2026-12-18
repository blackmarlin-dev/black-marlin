"""The five routes every app in benchmarks/frameworks serves, written the way FastAPI's docs show.

Run by benchmarks/frameworks/run.sh: uvicorn app:app --workers N --loop uvloop --http httptools.
"""
import os
import random
import uuid
from typing import Annotated

from fastapi import Depends, FastAPI
from fastapi.responses import PlainTextResponse
from pydantic import BaseModel, Field
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column

engine = create_async_engine(
    f"postgresql+asyncpg://bench:bench@{os.getenv('DB_HOST', '127.0.0.1')}:{os.getenv('DB_PORT', '5432')}/bench",
    pool_size=int(os.getenv("DB_POOL", "16")),
    max_overflow=0,
)
Session = async_sessionmaker(engine, expire_on_commit=False)


class Base(DeclarativeBase):
    pass


class World(Base):
    __tablename__ = "world"
    id: Mapped[int] = mapped_column(primary_key=True)
    random_number: Mapped[int] = mapped_column()


class WorldOut(BaseModel):
    id: int
    randomNumber: int


class Message(BaseModel):
    message: str


class OrderLine(BaseModel):
    sku: str = Field(min_length=1)
    quantity: int = Field(gt=0)


class CreateOrder(BaseModel):
    customer: str = Field(min_length=1, max_length=64)
    lines: list[OrderLine] = Field(min_length=1, max_length=50)


class Order(BaseModel):
    id: uuid.UUID
    customer: str
    items: int


async def session():
    async with Session() as s:
        yield s


Db = Annotated[AsyncSession, Depends(session)]
app = FastAPI()


def random_id() -> int:
    return random.randint(1, 10000)


def out(world: World) -> WorldOut:
    return WorldOut(id=world.id, randomNumber=world.random_number)


@app.get("/plaintext", response_class=PlainTextResponse)
async def plaintext() -> str:
    return "Hello, World!"


@app.get("/json")
async def json() -> Message:
    return Message(message="Hello, World!")


@app.post("/orders", status_code=201)
async def create(order: CreateOrder) -> Order:
    return Order(id=uuid.uuid4(), customer=order.customer, items=len(order.lines))


@app.get("/db")
async def db(s: Db) -> WorldOut:
    return out(await s.get(World, random_id()))


@app.get("/queries")
async def queries(s: Db, count: int = 1) -> list[WorldOut]:
    n = min(500, max(1, count))
    return [out(await s.get(World, random_id())) for _ in range(n)]
