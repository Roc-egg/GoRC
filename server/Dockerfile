# 信令服务镜像：先在仓库根目录执行 ./gradlew :server:installDist，再在 server/ 目录构建镜像。
FROM eclipse-temurin:21-jre
COPY build/install/server /opt/gorc-server
EXPOSE 21880
# 不以 root 运行。
USER 10001
ENTRYPOINT ["/opt/gorc-server/bin/server"]
