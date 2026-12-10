/** Selected photo requests carry reference IDs. Filesystem locations never cross the device boundary. */
export interface LocalPhotoRelayOwner {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}

type ReportPhotoContext = {
  readonly facilityId: string;
  readonly studentId: string;
  readonly serviceDate: string;
  readonly reportId: string;
  readonly revision: number;
};

export type LocalPhotoRelaySource = (ReportPhotoContext & { readonly kind: "report" }) | {
  readonly kind: "alert";
  readonly facilityId: string;
  readonly studentId: string;
  readonly alertId: string;
};

export type LocalPhotoRelayRequest =
  | (LocalPhotoRelaySource & { readonly evidenceId: string })
  | (ReportPhotoContext & { readonly kind: "timeline"; readonly segment: number; readonly at: string })
  | { readonly kind: "live"; readonly facilityId: string; readonly studentId: string; readonly after?: string };

export interface LocalPhotoRelayWindow {
  readonly sessionId: string;
  readonly start: string;
  readonly end: string;
  readonly at: string;
}

export interface LocalPhotoRelayImage {
  readonly capturedAt: string;
  readonly contentHash: string;
}

export interface LocalPhotoRelayTicket {
  readonly requestId: string;
  readonly expiresAt: string;
}

export type LocalPhotoRelayOffer = LocalPhotoRelayTicket & LocalPhotoRelayOwner & ({
  readonly captureId: string;
  readonly evidenceId: string | null;
  readonly capturedAt: string;
  readonly expectedHash: string | null;
  readonly byteSize: number | null;
} | { readonly window: LocalPhotoRelayWindow });

export type LocalPhotoRelayUnavailable = "permission_required" | "not_found" | "expired";
