FROM node:22-alpine
WORKDIR /app
COPY ai-mcp/package.json ai-mcp/package-lock.json ./
RUN npm ci --omit=dev
COPY ai-mcp/src ./src
COPY ai-mcp/scripts ./scripts
COPY ai-mcp/docker-writer.sh ./docker-writer.sh
COPY contracts/ai-mcp/v1 /contracts/ai-mcp/v1
ENV PORT=8083 MCP_STATE_DIR=/data
RUN sed -i 's/\r$//' ./docker-writer.sh && mkdir -p /data && chown node:node /data
EXPOSE 8083
VOLUME ["/data"]
USER node
ENTRYPOINT ["sh", "./docker-writer.sh"]
CMD ["node", "src/server.js"]
