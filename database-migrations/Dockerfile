FROM eclipse-temurin:21-jre-resolute
# 同步已安装的 glibc 和账号工具安全更新。各服务由 Java 直接启动，移除基础镜像附带的独立进程管理器。
RUN sed -i 's|http://|https://|g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=3 -o APT::Update::Error-Mode=any update \
    && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --only-upgrade --no-install-recommends libc-bin libc6 libc-gconv-modules-extra locales login.defs passwd \
    && rm -f /usr/bin/pebble \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
# -exec 才是可执行 fat jar；不带 classifier 的那个是给其它模块当依赖用的普通 jar。
COPY target/database-migrations-0.1.0-SNAPSHOT-exec.jar app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "app.jar"]
