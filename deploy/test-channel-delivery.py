#!/usr/bin/env python3
"""仅使用已缓存的镜像，临时 MySQL 与 Kafka 仅绑定本机，不连接已有业务栈。"""
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import uuid


def docker(*args, env=None):
    return subprocess.check_output(["docker", *args], text=True, env=env).strip()


def main():
    containers = []
    schema = "lc4j_delivery_it_" + uuid.uuid4().hex
    password = secrets.token_hex(24)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    try:
        mysql = docker("run", "--pull=never", "-d", "-p", "127.0.0.1::3306",
                       "-e", "MYSQL_RANDOM_ROOT_PASSWORD=yes", "-e", "MYSQL_DATABASE=" + schema,
                       "-e", "MYSQL_USER=delivery_it", "-e", "MYSQL_PASSWORD", "mysql:8.4.11",
                       env=dict(os.environ, MYSQL_PASSWORD=password))
        containers.append(mysql)
        kafka = docker("run", "--pull=never", "-d", "-p", f"127.0.0.1:{port}:9092",
                       "-e", "KAFKA_NODE_ID=1", "-e", "KAFKA_PROCESS_ROLES=broker,controller",
                       "-e", "KAFKA_LISTENERS=EXTERNAL://:9092,CONTROLLER://:9093,INTERNAL://:9094",
                       "-e", f"KAFKA_ADVERTISED_LISTENERS=EXTERNAL://127.0.0.1:{port},INTERNAL://localhost:9094",
                       "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=EXTERNAL:PLAINTEXT,INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT",
                       "-e", "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093",
                       "-e", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER",
                       "-e", "KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL",
                       "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1",
                       "-e", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0", "apache/kafka:3.7.1")
        containers.append(kafka)
        mysql_port = docker("port", mysql, "3306/tcp").split(":")[-1]
        for _ in range(90):
            if subprocess.run(["docker", "exec", mysql, "sh", "-c",
                               'MYSQL_PWD="$MYSQL_PASSWORD" mysql -h127.0.0.1 -udelivery_it "$MYSQL_DATABASE" -e "SELECT 1"'],
                              capture_output=True).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("isolated MySQL did not become ready")
        env = dict(os.environ, CHANNEL_DELIVERY_TEST_DB_PASSWORD=password,
                   CHANNEL_DELIVERY_TEST_DB_URL=f"jdbc:mysql://127.0.0.1:{mysql_port}/{schema}",
                   CHANNEL_DELIVERY_TEST_BROKER=f"127.0.0.1:{port}")
        subprocess.run(["mvn", "-o", "-B", "-pl", "channel-service", "-am",
                        "-Dtest=OutboundDeliveryJournalTest,KafkaDeliveryRecoveryTest",
                        "-Dsurefire.failIfNoSpecifiedTests=false", "test"],
                       env=env, cwd=Path(__file__).resolve().parents[1], check=True, timeout=240)
    finally:
        if containers:
            docker("rm", "-fv", *containers)


if __name__ == "__main__":
    main()
