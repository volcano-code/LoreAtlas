FROM python:3.12-slim AS build
WORKDIR /app
RUN pip install --no-cache-dir uv==0.12.23
COPY pyproject.toml uv.lock ./
COPY src ./src
RUN uv sync --frozen --no-dev

FROM python:3.12-slim
WORKDIR /app
RUN groupadd --system app && useradd --system --gid app app
COPY --from=build --chown=app:app /app /app
USER app
ENV PATH="/app/.venv/bin:$PATH" PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
EXPOSE 18081
HEALTHCHECK --interval=15s --timeout=4s --start-period=30s --retries=3 CMD python -c "import sys,urllib.request; redirect=urllib.request.HTTPRedirectHandler(); redirect.redirect_request=lambda *args: None; opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),redirect); response=opener.open('http://127.0.0.1:18081/ready', timeout=2); status=response.status; response.close(); sys.exit(0 if status==200 else 1)"
CMD ["uvicorn", "loreatlas_agent.api:app", "--host", "0.0.0.0", "--port", "18081"]
