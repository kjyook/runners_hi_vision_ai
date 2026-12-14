// Used by the two historical browser probes. Production builds always select local references.
export const legacyPhotoFixture = import.meta.env?.DEV === true
  && import.meta.env.MODE === "legacy-photo-transfer-test";
