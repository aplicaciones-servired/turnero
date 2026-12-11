import {
  Body,
  Controller,
  ForbiddenException,
  Get,
  Ip,
  NotFoundException,
  Param,
  ParseIntPipe,
  Post,
  Res,
  UseGuards,
} from "@nestjs/common";
import { Throttle } from "@nestjs/throttler";
import type { Response } from "express";
import { JwtAuthGuard } from "../auth/jwt-auth.guard";
import { RolesGuard } from "../auth/roles.guard";
import { Roles } from "../auth/roles.decorator";
import { ApkService } from "../apk/apk.service";
import { HeartbeatDto } from "./dto/heartbeat.dto";
import { ScreenCommandDto } from "./dto/screen-command.dto";
import { MonitorService } from "./monitor.service";

@Controller("monitor")
@Throttle({ default: { limit: 120, ttl: 60_000 } })
export class MonitorController {
  constructor(
    private readonly monitor: MonitorService,
    private readonly apk: ApkService
  ) {}

  @Post("heartbeat")
  heartbeat(@Body() dto: HeartbeatDto, @Ip() ip: string) {
    return this.monitor.heartbeat(dto, ip);
  }

  @UseGuards(JwtAuthGuard, RolesGuard)
  @Roles("admin")
  @Get("screens")
  screens() {
    return this.monitor.snapshot();
  }

  @UseGuards(JwtAuthGuard, RolesGuard)
  @Roles("admin")
  @Post("screens/:screen/command")
  command(
    @Param("screen", ParseIntPipe) screen: number,
    @Body() dto: ScreenCommandDto
  ) {
    return this.monitor.dispatchCommand(screen, dto);
  }

  @Get("apk/:token")
  downloadOta(@Param("token") token: string, @Res() res: Response) {
    if (!this.monitor.validateOtaToken(token)) {
      throw new ForbiddenException("Enlace de actualizacion invalido o expirado.");
    }
    const path = this.apk.apkPath();
    if (!path) {
      throw new NotFoundException("No hay un APK generado aun.");
    }
    res.setHeader("Content-Type", "application/vnd.android.package-archive");
    res.setHeader("Content-Disposition", 'attachment; filename="turnero.apk"');
    res.sendFile(path);
  }
}
