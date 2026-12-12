# 需先在仓库根 `mvn -DskipTests package` 生成 jar。
FROM eclipse-temurin:21-jre-resolute
# 基础镜像发布与 Ubuntu 安全更新存在时间差，仅更新已安装的 glibc 包。
RUN sed -i 's|http://|https://|g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=3 -o APT::Update::Error-Mode=any update \
    && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --only-upgrade --no-install-recommends libc-bin libc6 libc-gconv-modules-extra locales \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY target/conversation-service-0.1.0-SNAPSHOT.jar app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
