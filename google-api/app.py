from contextlib import AsyncExitStack, asynccontextmanager
from importlib import import_module

from fastapi import FastAPI


def create_app() -> FastAPI:
    # Register integrations explicitly. Request paths never select an upstream URL.
    integrations = {
        "/google": import_module("routes.google-mcp").create_server(),
    }

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        # Mounted MCP applications need their own startup and shutdown.
        async with AsyncExitStack() as stack:
            for server in integrations.values():
                await stack.enter_async_context(server.lifespan(server))
            yield

    gateway = FastAPI(title="MCP gateway", lifespan=lifespan, openapi_url=None)
    for prefix, server in integrations.items():
        gateway.mount(prefix, server)
    return gateway


app = create_app()
