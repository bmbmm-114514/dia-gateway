FROM node:22-alpine
WORKDIR /app
COPY server.mjs /app/server.mjs
COPY rawhttp.mjs /app/rawhttp.mjs
COPY account.mjs /app/account.mjs
COPY admin.html /app/admin.html
ENV PORT=19198
ENV DIA_STATE=/data/state.json
ENV DIA_ACCOUNTS=/data/accounts.json
ENV DIA_ADMIN_HTML=/app/admin.html
EXPOSE 19198
VOLUME /data
CMD ["node", "/app/server.mjs"]
