# 需先在仓库根 `mvn -DskipTests package` 生成 jar。
FROM eclipse-temurin:21-jre-resolute AS base
# 同步已安装的 glibc 和账号工具安全更新。各服务由 Java 直接启动，移除基础镜像附带的独立进程管理器。
RUN sed -i 's|http://|https://|g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o Acquire::Retries=3 -o APT::Update::Error-Mode=any update \
    && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --only-upgrade --no-install-recommends libc-bin libc6 libc-gconv-modules-extra locales login.defs passwd \
    && rm -f /usr/bin/pebble \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
EXPOSE 8084
ENTRYPOINT ["java", "-jar", "app.jar"]

# 依赖层先于应用 jar，后续代码迭代可复用语言包与引擎安装缓存。
FROM base AS ocr-dependencies
RUN apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=3 -o Acquire::https::Timeout=30 install -y --no-install-recommends tesseract-ocr tesseract-ocr-eng tesseract-ocr-chi-sim tesseract-ocr-osd \
    && rm -rf /var/lib/apt/lists/*

# 解析角色使用完整 OCR 镜像；识别本地文件，运行期不下载语言包。
FROM ocr-dependencies AS ocr
COPY target/knowledge-service-0.1.0-SNAPSHOT.jar app.jar

# 纯查询/受理角色可显式采用 slim，同时关闭 OCR，避免装入无用依赖。
FROM base AS slim
COPY target/knowledge-service-0.1.0-SNAPSHOT.jar app.jar

# 默认构建与 combined 运行均包含 OCR 依赖，避免开关已开但引擎缺失。
FROM ocr AS runtime
