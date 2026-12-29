import httpx2
from fastmcp.client.transports import StreamableHttpTransport
from fastmcp.server import create_proxy


def mcp_proxy(name: str, url: str, auth: httpx2.Auth):
    def upstream_client(**options):
        # Start a separate connection. Never pass through caller-supplied headers,
        # cookies or credentials, or follow redirects with the gateway's token.
        return httpx2.AsyncClient(
            auth=auth,
            follow_redirects=False,
            timeout=options.get("timeout", httpx2.Timeout(30, read=None)),
        )

    transport = StreamableHttpTransport(url, httpx_client_factory=upstream_client)
    return create_proxy(
        transport, name=name, mask_error_details=True, provider_error_strategy="raise"
    )
