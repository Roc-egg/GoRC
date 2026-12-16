# 信令服务镜像：先在仓库根目录执行 ./gradlew :server:installDist，再在 server/ 目录构建镜像。
FROM eclipse-temurin:21-jre
COPY build/install/server /opt/gorc-server
# 设备登记数据库放在卷里，升级镜像不丢失设备码绑定。
ENV GORC_DB_PATH=/data/gorc-signal.db \
    GORC_METRICS_HOST=0.0.0.0
RUN mkdir -p /data && chown 10001 /data
VOLUME /data
# 21880：信令（前置 TLS 反代）；21881：Prometheus 指标，只给内网，不要映射到公网。
EXPOSE 21880 21881
# 不以 root 运行。
USER 10001
ENTRYPOINT ["/opt/gorc-server/bin/server"]
