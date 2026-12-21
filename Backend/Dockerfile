FROM node:22-alpine

WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci --omit=dev && npm cache clean --force

COPY src ./src

# Persistent JSON store for JWT sessions & user preferences (mount ./data:/app/data).
RUN mkdir -p /app/data && chown -R node:node /app
USER node

ENV NODE_ENV=production
ENV HOST=0.0.0.0
ENV PORT=3100
ENV SESSION_STORE_PATH=/app/data/sessions.json
ENV PREFERENCES_STORE_PATH=/app/data/preferences.json

EXPOSE 3100

CMD ["node", "src/server.js"]
