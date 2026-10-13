import "reflect-metadata";
import type { INestApplication, NestApplicationOptions } from "@nestjs/common";
import { NestFactory } from "@nestjs/core";
import { AppModule } from "./app.module.js";

export async function createApplication(
  options: NestApplicationOptions = {},
): Promise<INestApplication> {
  return NestFactory.create(AppModule, options);
}
