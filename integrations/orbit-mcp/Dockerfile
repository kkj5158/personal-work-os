FROM node:24.22.1-alpine
RUN apk add --no-cache su-exec
ENV NODE_ENV=production
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund
COPY server.mjs money-tools.mjs diary-tools.mjs study-tools.mjs work-queue-tools.mjs goal-handoff.mjs ./
COPY remote ./remote
RUN mkdir /data && chown node:node /data
COPY --chmod=755 remote/start.sh /usr/local/bin/orbit-start
EXPOSE 3000
ENTRYPOINT ["/usr/local/bin/orbit-start"]
