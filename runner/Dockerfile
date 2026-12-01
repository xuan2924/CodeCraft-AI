FROM eclipse-temurin:21-jdk-jammy

ARG JUNIT_VERSION=1.12.2

RUN apt-get update && apt-get install -y --no-install-recommends \
      maven git bash curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /opt/runner /opt/problems /run/codecraft /cache/m2 /workspace \
    && curl -fsSL "https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/${JUNIT_VERSION}/junit-platform-console-standalone-${JUNIT_VERSION}.jar" \
       -o /opt/runner/junit-platform-console-standalone.jar

COPY runner/HotTestDaemon.java runner/JunitForkRunner.java /opt/runner/
COPY problems /opt/problems

# Compile daemon + fork runner and build AppCDS shared archive for fast L2 child JVM startup (~130-180ms)
RUN javac --release 21 -cp /opt/runner/junit-platform-console-standalone.jar -d /opt/runner \
      /opt/runner/HotTestDaemon.java /opt/runner/JunitForkRunner.java \
    && mkdir -p /tmp/cds-warmup \
    && printf 'import org.junit.jupiter.api.Test; public class WarmupTest { @Test void ok() {} }\n' > /tmp/cds-warmup/WarmupTest.java \
    && javac --release 21 -cp /opt/runner/junit-platform-console-standalone.jar -d /tmp/cds-warmup /tmp/cds-warmup/WarmupTest.java \
    && java -XX:DumpLoadedClassList=/opt/runner/junit.classlist \
       -cp /tmp/cds-warmup:/opt/runner/junit-platform-console-standalone.jar:/opt/runner \
       JunitForkRunner WarmupTest > /dev/null \
    && java -Xshare:dump -XX:SharedClassListFile=/opt/runner/junit.classlist \
       -XX:SharedArchiveFile=/opt/runner/junit-appcds.jsa \
       -cp /opt/runner/junit-platform-console-standalone.jar:/opt/runner \
       > /dev/null \
    && rm -rf /tmp/cds-warmup /opt/runner/junit.classlist

# Non-root runtime user
RUN useradd -m -u 10001 -s /bin/bash runner \
    && chown -R runner:runner /run/codecraft /cache /workspace

USER runner
WORKDIR /workspace
ENV MAVEN_OPTS="-Dmaven.repo.local=/cache/m2"
CMD ["java", "-Xmx384m", "-cp", "/opt/runner", "HotTestDaemon", "--sock", "/run/codecraft/test.sock"]
