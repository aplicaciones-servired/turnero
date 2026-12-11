import { Module } from "@nestjs/common";
import { ApkModule } from "../apk/apk.module";
import { MonitorController } from "./monitor.controller";
import { MonitorService } from "./monitor.service";

@Module({
  imports: [ApkModule],
  controllers: [MonitorController],
  providers: [MonitorService],
  exports: [MonitorService],
})
export class MonitorModule {}
