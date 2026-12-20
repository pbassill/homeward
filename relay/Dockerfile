# Build: docker build -t homeward-relay:local .
FROM golang:1.26-alpine@sha256:4d2cf55d41880773be5cf6ad35fbdd53d3555d44e476a7892594482eac973bbe AS build
WORKDIR /src
COPY go.mod ./
COPY cmd ./cmd
COPY internal ./internal
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/homeward-relay ./cmd/homeward-relay \
 && mkdir -m 0700 /out/data

# Only the static binary and an empty data directory. There is no shell in this image.
FROM scratch
COPY --from=build /out/homeward-relay /homeward-relay
# A new named volume takes over this directory's owner, so the relay can write to it.
COPY --from=build --chown=65532:65532 /out/data /data
USER 65532:65532
ENV HOMEWARD_LISTEN=0.0.0.0:8787 HOMEWARD_DATA=/data
EXPOSE 8787
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s CMD ["/homeward-relay", "-healthcheck"]
ENTRYPOINT ["/homeward-relay"]
