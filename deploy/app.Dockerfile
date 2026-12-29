# syntax=docker/dockerfile:1
#
# Builds the two Behave web deployables from source:
#   --target behave      Behave7 web app  (projects/behave,     main ns behave.server)
#   --target behave-cms  Behave VMS / CMS (projects/behave_cms, main ns behave-cms.server)
#
# Build context is the repository root (Polylith :local/root deps reach
# across components/ and bases/). See deploy/README.org.

# Jars are the same on every CPU, so the build stages run natively
# ($BUILDPLATFORM) even when the image is for another one.
ARG BUILD_IMAGE=clojure:temurin-17-tools-deps-1.12.8.1686-noble@sha256:3a05b7b7361ce11878bedb408d0c807e67d971ce5cb4d2e3a6394916f8f74109
ARG RUNTIME_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

##############################################################################
# deps-files: only the deps.edn files, so the dependency layer below is
# cached until a deps.edn changes (not on every source edit).
##############################################################################
FROM --platform=$BUILDPLATFORM ${BUILD_IMAGE} AS deps-files
WORKDIR /src
COPY . .
RUN mkdir /deps && find . -name deps.edn -not -path './deploy/*' | tar -cf - -T - | tar -xf - -C /deps

##############################################################################
# deps: resolve every Maven/git dependency at build time (never at runtime).
##############################################################################
FROM --platform=$BUILDPLATFORM ${BUILD_IMAGE} AS deps
WORKDIR /src
COPY --from=deps-files /deps/ ./
# -Sthreads 1: parallel git-dep clones race on the same gitlibs dir.
RUN cd projects/behave     && clojure -Sthreads 1 -P -M:compile-cljs && clojure -P -X:build-uberjar \
 && cd ../behave_cms       && clojure -P -M:compile-cljs && clojure -P -M:server && clojure -P -X:build-uberjar

##############################################################################
# build: the same steps the release workflow uses (.github/workflows/jar-only.yml
# and the projects' bb.edn `build-js` / `uber` tasks).
##############################################################################
FROM deps AS build
COPY . .
# The uberjar build names the jar after `git show`/`git rev-parse HEAD`. The
# build context has no .git, so record the source in a throwaway repo.
ARG GIT_SHA=unknown
RUN git init -q \
 && git add -A \
 && GIT_AUTHOR_DATE=2000-01-01T00:00:00Z GIT_COMMITTER_DATE=2000-01-01T00:00:00Z \
    git -c user.name=docker -c user.email=docker@localhost commit -qm "source ${GIT_SHA}"

FROM build AS build-behave
WORKDIR /src/projects/behave
# As in jar-only.yml: AOT compilation loads config.edn, so the secret-free
# standalone config is baked in. At runtime the entrypoint puts the real
# config.edn earlier on the classpath, which shadows this one.
RUN cp resources/config.standalone.edn resources/config.edn \
 && clojure -M:compile-cljs \
 && clojure -X:build-uberjar \
 && mv target/behave7-*-standalone.jar /behave.jar

FROM build AS build-behave-cms
WORKDIR /src/projects/behave_cms
RUN clojure -M:compile-cljs \
 && clojure -X:build-uberjar \
 && mv target/behave-cms-*-standalone.jar /behave-cms.jar

##############################################################################
# runtime base: JRE only, non-root user, config rendered at start-up.
##############################################################################
FROM ${RUNTIME_IMAGE} AS runtime
# Ubuntu fixes released since the base image was built. Docker caches this
# layer: build with --no-cache-filter runtime to pick up newer ones.
RUN apt-get update -qq && apt-get upgrade -y -qq && rm -rf /var/lib/apt/lists/*
RUN groupadd --system --gid 10001 sig-app \
 && useradd --system --uid 10001 --gid sig-app --home-dir /var/lib/app --shell /usr/sbin/nologin sig-app \
 && mkdir -p /var/lib/app /etc/app \
 && chown sig-app:sig-app /var/lib/app /etc/app
COPY deploy/app/entrypoint.sh /usr/local/bin/entrypoint.sh
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75" \
    HTTP_PORT=8080
USER sig-app
WORKDIR /var/lib/app
VOLUME /var/lib/app
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=5s --start-period=120s --retries=5 \
  CMD curl -fsS -o /dev/null "http://127.0.0.1:${HTTP_PORT}/" || exit 1
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]

FROM runtime AS behave
ENV APP_MAIN=behave.server
COPY --from=build-behave /behave.jar /app/app.jar
COPY deploy/app/behave.config.edn.tmpl /app/config.edn.tmpl

FROM runtime AS behave-cms
ENV APP_MAIN=behave-cms.server
COPY --from=build-behave-cms /behave-cms.jar /app/app.jar
COPY deploy/app/behave-cms.config.edn.tmpl /app/config.edn.tmpl
# schema-migrate `load-file`s every migration from a real directory found via
# io/resource, which fails inside a jar; ship them as a classpath directory.
COPY projects/behave_cms/resources/migrations /app/resources/migrations
