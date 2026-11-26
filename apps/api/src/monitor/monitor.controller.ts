import { Body, Controller, Get, Ip, Post, UseGuards } from "@nestjs/common";
import { Throttle } from "@nestjs/throttler";
import { JwtAuthGuard } from "../auth/jwt-auth.guard";
import { RolesGuard } from "../auth/roles.guard";
import { Roles } from "../auth/roles.decorator";
import { HeartbeatDto } from "./dto/heartbeat.dto";
import { MonitorService } from "./monitor.service";

@Controller("monitor")
@Throttle({ default: { limit: 120, ttl: 60_000 } })
export class MonitorController {
  constructor(private readonly monitor: MonitorService) {}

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
}
