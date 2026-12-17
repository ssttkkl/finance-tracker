# Rust 服务端与 CLI 的镜像：一次构建产出 ft-server 与 ft-cli。
#
# 构建（在仓库根目录）：
#   docker build -f compose/rust/Dockerfile -t finance-tracker-api compose/rust
FROM rust:1-bookworm AS build
WORKDIR /src
COPY scripts/install-pdfium.sh ./scripts/
RUN sh scripts/install-pdfium.sh /opt/pdfium
COPY Cargo.toml Cargo.lock ./
COPY schema ./schema
COPY crates ./crates
RUN cargo build --release --locked -p ft-server -p ft-cli

FROM debian:bookworm-slim AS runtime
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl libstdc++6 \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --create-home --uid 10001 app \
    && mkdir -p /data && chown app:app /data
COPY --from=build /opt/pdfium/ /usr/local/bin/
COPY --from=build /src/target/release/ft-server /usr/local/bin/ft-server
COPY --from=build /src/target/release/ft-cli /usr/local/bin/ft-cli
ENV FT_BIND=0.0.0.0:8080
EXPOSE 8080
USER app
WORKDIR /data
ENTRYPOINT ["/usr/local/bin/ft-server"]
