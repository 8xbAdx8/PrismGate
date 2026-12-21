# ============================================================================
# PrismGate Mock LLM 多阶段生产级 Dockerfile
# ============================================================================
FROM maven:3.9-eclipse-temurin-21-alpine AS builder
WORKDIR /app

RUN mkdir -p /root/.m2 && cat <<'EOF' > /root/.m2/settings.xml
<settings>
  <mirrors>
    <mirror>
      <id>huaweicloud</id>
      <mirrorOf>central</mirrorOf>
      <name>HuaweiCloud Maven Mirror</name>
      <url>https://repo.huaweicloud.com/repository/maven/</url>
    </mirror>
  </mirrors>
</settings>
EOF

COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,id=m2-prismgate-mock,target=/root/.m2/repository \
    env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy -u ALL_PROXY -u all_proxy \
    mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

COPY --from=builder /app/target/*.jar app.jar

ENV SERVER_PORT=9001 \
    TZ=Asia/Shanghai \
    JAVA_OPTS="-Xms128m -Xmx256m -Dfile.encoding=UTF-8"

EXPOSE 9001

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
