FROM eclipse-temurin:21-jdk AS builder
WORKDIR /app

COPY . .

RUN bash build.sh

FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=builder /app/pulse-server.jar /app/
COPY --from=builder /app/config.txt /app/
COPY --from=builder /app/web /app/web

EXPOSE 9000

RUN echo '#!/bin/sh' > start.sh && \
    echo 'if [ -n "$PORT" ]; then' >> start.sh && \
    echo '  sed -i "s/^subscriber_port = .*/subscriber_port = $PORT/" config.txt' >> start.sh && \
    echo '  echo "Updated subscriber_port to $PORT"' >> start.sh && \
    echo 'fi' >> start.sh && \
    echo 'exec java -jar pulse-server.jar config.txt' >> start.sh && \
    chmod +x start.sh

CMD ["./start.sh"]
