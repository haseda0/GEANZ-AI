FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

WORKDIR /app

COPY pyproject.toml README.md LICENSE ./
COPY geanz-jarvis/geanz_mcp.py geanz-jarvis/mcp_security.py ./geanz-jarvis/
COPY geanz-jarvis/server ./geanz-jarvis/server

RUN pip install --no-cache-dir . && \
    useradd --system --create-home --uid 10001 appuser && \
    mkdir -p /tmp/geanz_mcp_data && \
    chown -R appuser:appuser /app /tmp/geanz_mcp_data

ENV GEANZ_MCP_DATA_DIR=/tmp/geanz_mcp_data \
    HOME=/home/appuser

USER appuser

HEALTHCHECK --interval=30s --timeout=10s --retries=3 \
    CMD ["python", "-c", "import geanz_mcp; assert callable(geanz_mcp.main); assert 'tok_123456789' not in str(geanz_mcp.geanz_security_redact('Bearer tok_123456789'))"]

ENTRYPOINT ["geanz-mcp"]
