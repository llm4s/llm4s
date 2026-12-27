# PostgreSQL 17 with pgvector and pg_textsearch, for the BM25 suites (PGTEXTSEARCH_TEST_URL)
FROM pgvector/pgvector:pg17
RUN apt-get update \
 && apt-get install -y --no-install-recommends build-essential ca-certificates git postgresql-server-dev-17
# the commit of v1.6.1, named by hash because a tag can be moved
RUN git init /tmp/pg_textsearch \
 && git -C /tmp/pg_textsearch fetch --depth 1 https://github.com/timescale/pg_textsearch.git \
      857aa8e74cee744a7893a19d67281517011c64f8 \
 && git -C /tmp/pg_textsearch checkout FETCH_HEAD \
 && make -C /tmp/pg_textsearch \
 && make -C /tmp/pg_textsearch install
CMD ["postgres", "-c", "shared_preload_libraries=pg_textsearch"]
