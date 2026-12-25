# PostgreSQL 17 with pgvector and pg_textsearch, for the BM25 suites (PGTEXTSEARCH_TEST_URL)
FROM pgvector/pgvector:pg17
RUN apt-get update \
 && apt-get install -y --no-install-recommends build-essential ca-certificates git postgresql-server-dev-17
RUN git clone --depth 1 --branch v1.6.1 https://github.com/timescale/pg_textsearch.git /tmp/pg_textsearch \
 && make -C /tmp/pg_textsearch \
 && make -C /tmp/pg_textsearch install
CMD ["postgres", "-c", "shared_preload_libraries=pg_textsearch"]
