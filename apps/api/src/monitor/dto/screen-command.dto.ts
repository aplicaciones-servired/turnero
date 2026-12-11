import { Type } from "class-transformer";
import {
  IsBoolean,
  IsIn,
  IsInt,
  IsOptional,
  IsString,
  Max,
  MaxLength,
  Min,
} from "class-validator";
import type { ScreenCommandType } from "@turnero/shared";

const COMMAND_TYPES: ScreenCommandType[] = [
  "reload",
  "clear_cache",
  "restart_webview",
  "set_videos",
  "set_screen",
  "set_url",
  "open_overlay_settings",
  "open_battery_settings",
  "open_home_settings",
  "update_apk",
  "exit_kiosk",
  "enter_kiosk",
];

export class ScreenCommandDto {
  @IsIn(COMMAND_TYPES)
  type!: ScreenCommandType;

  @IsOptional()
  @IsBoolean()
  videosEnabled?: boolean;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(1)
  @Max(99)
  targetScreen?: number;

  @IsOptional()
  @IsString()
  @MaxLength(300)
  targetUrl?: string;
}
