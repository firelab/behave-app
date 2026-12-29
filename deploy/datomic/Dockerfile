# syntax=docker/dockerfile:1
#
# Datomic Pro transactor (and console) for Behave's CMS/VMS.
# Datomic Pro is free (Apache-2.0 binaries, no licence key). The version
# matches com.datomic/peer in bases/datomic_store/deps.edn and production.

ARG RUNTIME_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

FROM --platform=$BUILDPLATFORM ${RUNTIME_IMAGE} AS download
ARG DATOMIC_VERSION=1.0.7745
ADD --checksum=sha256:60ac6bc5f04fefb85a5aeef6a5e6c5369c5a880ca6b9f205e00a12719e7bd2dc \
    https://datomic-pro-downloads.s3.amazonaws.com/${DATOMIC_VERSION}/datomic-pro-${DATOMIC_VERSION}.zip /tmp/datomic.zip
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends unzip >/dev/null \
 && unzip -q /tmp/datomic.zip -d /tmp \
 && mkdir /opt/datomic \
 && cd /tmp/datomic-pro-${DATOMIC_VERSION} \
 && cp -r bin lib resources config VERSION LICENSE* *transactor*.jar /opt/datomic/

FROM ${RUNTIME_IMAGE} AS runtime
# Ubuntu fixes released since the base image was built. Docker caches this
# layer: build with --no-cache-filter runtime to pick up newer ones.
RUN apt-get update -qq && apt-get upgrade -y -qq && rm -rf /var/lib/apt/lists/*
RUN groupadd --system --gid 10001 datomic \
 && useradd --system --uid 10001 --gid datomic --home-dir /opt/datomic --shell /usr/sbin/nologin datomic
COPY --from=download /opt/datomic /opt/datomic
COPY entrypoint.sh /usr/local/bin/entrypoint.sh
RUN mkdir -p /var/lib/datomic && chown datomic:datomic /var/lib/datomic
USER datomic
WORKDIR /opt/datomic
# 4334: peer <-> transactor; 9999: /health (transactor); 8080: console
EXPOSE 4334 9999 8080
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
CMD ["transactor"]
