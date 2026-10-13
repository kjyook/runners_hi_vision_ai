import { estimated, unavailable, type VisionDeviceProfile } from "@runners-high/contracts";

interface GPUProbe {
  requestAdapter(): Promise<{ features: Iterable<string>; limits: object } | null>;
}
export async function probeVisionDevice(): Promise<VisionDeviceProfile> {
  const navigatorProbe = navigator as Navigator & { deviceMemory?: number; gpu?: GPUProbe };
  const deviceMemoryGB = typeof navigatorProbe.deviceMemory === "number" ? estimated(navigatorProbe.deviceMemory, "coarse_browser_hint_not_free_ram") : unavailable("device_memory_api_unavailable");
  const base = { browser: navigator.userAgent, platform: navigator.platform, hardwareConcurrency: navigator.hardwareConcurrency || null, deviceMemoryGB };
  if (!navigatorProbe.gpu) return { ...base, webgpu: { status: "unavailable", features: [], limits: {} } };
  try {
    const adapter = await navigatorProbe.gpu.requestAdapter();
    if (!adapter) return { ...base, webgpu: { status: "unavailable", features: [], limits: {} } };
    const limits: Record<string, number> = {};
    for (const name of ["maxBufferSize", "maxStorageBufferBindingSize", "maxComputeWorkgroupStorageSize", "maxComputeInvocationsPerWorkgroup", "maxTextureDimension2D"]) {
      const value = (adapter.limits as unknown as Record<string, unknown>)[name];
      if (typeof value === "number") limits[name] = value;
    }
    return { ...base, webgpu: { status: "available", features: [...adapter.features].sort(), limits } };
  } catch { return { ...base, webgpu: { status: "probe_error", features: [], limits: {} } }; }
}

export async function inspectVisionStorage(): Promise<{ usage: number | null; quota: number | null; reason: string | null }> {
  if (!navigator.storage?.estimate) return { usage: null, quota: null, reason: "storage_estimate_unavailable" };
  try { const estimate = await navigator.storage.estimate(); return { usage: estimate.usage ?? null, quota: estimate.quota ?? null, reason: null }; }
  catch { return { usage: null, quota: null, reason: "storage_estimate_failed" }; }
}

/** Only model-runtime cache names; never deletes all of the site's caches. */
export async function clearVisionModelCache(): Promise<{ deleted: readonly string[]; state: "deleted" | "unavailable" }> {
  if (!("caches" in globalThis)) return { deleted: [], state: "unavailable" };
  try {
    const keys = (await caches.keys()).filter((name) => name === "transformers-cache" || name.startsWith("vision-model-"));
    const deleted: string[] = [];
    for (const name of keys) if (await caches.delete(name)) deleted.push(name);
    return { deleted, state: "deleted" };
  } catch { return { deleted: [], state: "unavailable" }; }
}
