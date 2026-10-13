export function getServerOptions(env: NodeJS.ProcessEnv = process.env): {
  host: string;
  port: number;
} {
  const portValue = env.PORT ?? "3001";
  const port = Number(portValue);

  if (!/^\d+$/.test(portValue) || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("PORT는 1부터 65535 사이의 정수여야 합니다.");
  }

  return { host: env.HOST?.trim() || "127.0.0.1", port };
}
