# The workspace-runner image with Scala CLI, for `org.llm4s.samples.workspace.ScalaFixerExample`.
#
#   docker build --build-arg RUNNER=llm4s/workspace-runner:<tag> -t llm4s/workspace-scala-cli modules/workspace/workspaceSamples/src/main/docker/scala-cli
#
# Commands in the workspace have no network, so the compiler and MUnit are downloaded here, into the runner's home.
ARG RUNNER
FROM virtuslab/scala-cli-slim:1.20.0 AS scala-cli
FROM ${RUNNER}
USER root
COPY --from=scala-cli /usr/local/bin/scala-cli /usr/local/lib/scala-cli/scala-cli
# The runner has the uid that owns the workspace directory, so any uid, with another home in /etc/passwd or no entry
# there. Scala CLI ignores HOME: it takes its home from /etc/passwd unless both user.home and the XDG variables say
# otherwise, and a command does not inherit them from the image, so this script sets them
RUN printf '%s\n' '#!/bin/sh' \
      'home=/home/llm4s-runner' \
      'export JAVA_OPTS="-Duser.home=$home" XDG_CACHE_HOME="$home/.cache" XDG_CONFIG_HOME="$home/.config"' \
      'export XDG_DATA_HOME="$home/.local/share"' \
      'exec /usr/local/lib/scala-cli/scala-cli "$@"' \
      > /usr/local/bin/scala-cli && chmod 0755 /usr/local/bin/scala-cli
# The entry point gives the home to the runner's user, with mode 0700, but not what is in it: hence the chmod, which
# lets that user, whatever its uid, write to the caches
RUN mkdir -p /tmp/warm/src /tmp/warm/test && cd /tmp/warm && \
    echo '//> using scala 3.7.1' > project.scala && \
    echo '//> using test.dep org.scalameta::munit::1.0.0' >> project.scala && \
    echo 'object Warm' > src/Warm.scala && \
    echo 'class WarmSuite extends munit.FunSuite { test("warm") { assert(true) } }' > test/Warm.test.scala && \
    scala-cli compile --server=false . && scala-cli test --server=false . && rm -r /tmp/warm && \
    chmod -R a+rwX /home/llm4s-runner/.cache
WORKDIR /workspace
