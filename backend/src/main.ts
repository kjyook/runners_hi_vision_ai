import { createApplication } from "./app.js";
import { getServerOptions } from "./server-options.js";

async function bootstrap(): Promise<void> {
  const { host, port } = getServerOptions();
  const app = await createApplication();
  app.enableShutdownHooks();
  await app.listen(port, host);
}

void bootstrap().catch((error: unknown) => {
  console.error(
    "백엔드를 시작하지 못했습니다.",
    error instanceof Error ? error.message : "알 수 없는 오류",
  );
  process.exitCode = 1;
});
