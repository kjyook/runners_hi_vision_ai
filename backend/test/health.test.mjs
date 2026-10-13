import assert from "node:assert/strict";
import test from "node:test";
import { createApplication } from "../dist/app.js";

test("health는 실제 HTTP 서버에서 공통 상태 계약을 반환한다", async () => {
  const app = await createApplication({ logger: false });

  try {
    await app.listen(0, "127.0.0.1");
    const origin = await app.getUrl();
    const response = await fetch(`${origin}/health`);

    assert.equal(response.status, 200);
    assert.match(response.headers.get("content-type") ?? "", /application\/json/);
    assert.deepEqual(await response.json(), {
      status: "ok",
      service: "runners-high-backend",
    });

    const missing = await fetch(`${origin}/not-implemented`);
    assert.equal(missing.status, 404);
  } finally {
    await app.close();
  }
});
