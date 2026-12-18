# syntax=docker/dockerfile:1
#
# Datomic Pro transactor (and console) for Behave's CMS/VMS.
# Datomic Pro is free (Apache-2.0 binaries, no licence key). The version
# matches com.datomic/peer in bases/datomic_store/deps.edn and production.

ARG RUNTIME_IMAGE=eclipse-temurin:21.0.13_9-jre-noble@sha256:b4f9d2a0bc273417cf5219b7b832bbf0493ed500b7b57d5001d9f83374659060

FROM ${RUNTIME_IMAGE} AS download
ARG DATOMIC_VERSION=1.0.7075
ADD --checksum=sha256:8fe194b48ef8d75eaf5fbb51f4491183719f74cf0a5eb6dccf88c5c6515ca63b \
    https://datomic-pro-downloads.s3.amazonaws.com/${DATOMIC_VERSION}/datomic-pro-${DATOMIC_VERSION}.zip /tmp/datomic.zip
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends unzip >/dev/null \
 && unzip -q /tmp/datomic.zip -d /tmp \
 && mkdir /opt/datomic \
 && cd /tmp/datomic-pro-${DATOMIC_VERSION} \
 && cp -r bin lib resources config VERSION LICENSE* *transactor*.jar /opt/datomic/

FROM ${RUNTIME_IMAGE}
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
