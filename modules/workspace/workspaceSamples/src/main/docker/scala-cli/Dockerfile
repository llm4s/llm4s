# The workspace-runner image with Scala CLI, for `org.llm4s.samples.workspace.ScalaFixerExample`.
#
#   docker build --build-arg RUNNER=llm4s/workspace-runner:<tag> -t llm4s/workspace-scala-cli modules/workspace/workspaceSamples/src/main/docker/scala-cli
#
# Commands in the workspace have no network, so the compiler and MUnit are downloaded here, into the runner's home.
ARG RUNNER
FROM virtuslab/scala-cli-slim:1.20.0 AS scala-cli
FROM ${RUNNER}
USER root
COPY --from=scala-cli /usr/local/bin/scala-cli /usr/local/bin/scala-cli
# 1001 is the user the runner has when the workspace directory is root's, as a Docker Desktop mount is. Scala CLI takes
# its home from /etc/passwd, not HOME
RUN usermod -d /home/llm4s-runner "$(id -nu 1001)" && install -d -o 1001 -g 1001 /home/llm4s-runner
USER 1001
ENV HOME=/home/llm4s-runner
WORKDIR /home/llm4s-runner
RUN mkdir -p /tmp/warm/src /tmp/warm/test && cd /tmp/warm && \
    echo '//> using scala 3.7.1' > project.scala && \
    echo '//> using test.dep org.scalameta::munit::1.0.0' >> project.scala && \
    echo 'object Warm' > src/Warm.scala && \
    echo 'class WarmSuite extends munit.FunSuite { test("warm") { assert(true) } }' > test/Warm.test.scala && \
    scala-cli compile --server=false . && scala-cli test --server=false . && rm -r /tmp/warm
USER root
# the entry point hands the home to the runner's user, and may do so only while root owns it
RUN chown root:root /home/llm4s-runner
WORKDIR /workspace
