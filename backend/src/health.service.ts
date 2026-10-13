import { Injectable } from "@nestjs/common";
import type { HealthResponse } from "@runners-high/contracts";

@Injectable()
export class HealthService {
  getHealth(): HealthResponse {
    return { status: "ok", service: "runners-high-backend" };
  }
}
