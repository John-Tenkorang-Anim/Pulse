FROM eclipse-temurin:21-jdk AS builder
WORKDIR /app

COPY . .

RUN bash build.sh

FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=builder /app/pulse-server.jar /app/
COPY --from=builder /app/config.example.txt /app/config.txt
COPY --from=builder /app/web /app/web

EXPOSE 8080

RUN echo '#!/bin/sh' > start.sh && \
    echo 'exec java -jar pulse-server.jar config.txt' >> start.sh && \
    chmod +x start.sh

CMD ["./start.sh"]
