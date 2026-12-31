FROM node:24-alpine

WORKDIR /app
COPY package.json ./
COPY src ./src
COPY web ./web

ENV HOST=0.0.0.0 \
    PORT=5000 \
    DB_PATH=/data/kosync.db

VOLUME ["/data"]
EXPOSE 5000

CMD ["node", "src/index.mjs"]
