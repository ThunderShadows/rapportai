from fastapi import FastAPI


def create_app() -> FastAPI:
    """Build a new application instance (one per process, or one per test)."""
    app = FastAPI(title="agent-service")

    @app.get("/healthz")
    def healthz() -> dict[str, str]:
        # Liveness only: the process is up. Dependency checks belong in a separate readiness probe.
        return {"status": "ok"}

    return app
