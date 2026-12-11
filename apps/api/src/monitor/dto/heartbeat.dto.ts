import { Type } from "class-transformer";
import {
  IsArray,
  IsBoolean,
  IsIn,
  IsInt,
  IsOptional,
  IsString,
  Max,
  MaxLength,
  Min,
} from "class-validator";

export class HeartbeatDto {
  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(1)
  @Max(99)
  screen?: number;

  @IsOptional()
  @IsIn(["web", "apk", "agent"])
  source?: "web" | "apk" | "agent";

  @IsOptional()
  @IsString()
  @MaxLength(40)
  version?: string;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  versionCode?: number;

  @IsOptional()
  @IsString()
  @MaxLength(40)
  androidVersion?: string;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  sdkInt?: number;

  @IsOptional()
  @IsString()
  @MaxLength(120)
  deviceModel?: string;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  ramFreeMb?: number;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  ramTotalMb?: number;

  @IsOptional()
  @IsBoolean()
  lowMemory?: boolean;

  @IsOptional()
  @IsBoolean()
  canDrawOverlays?: boolean;

  @IsOptional()
  @IsBoolean()
  ignoringBatteryOptimizations?: boolean;

  @IsOptional()
  @IsBoolean()
  isDefaultHome?: boolean;

  @IsOptional()
  @IsBoolean()
  isDeviceOwner?: boolean;

  @IsOptional()
  @IsBoolean()
  inLockTaskMode?: boolean;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  uptimeSec?: number;

  @IsOptional()
  @IsString()
  @MaxLength(80)
  lastExitReason?: string;

  @IsOptional()
  @IsString()
  @MaxLength(300)
  lastExitDescription?: string;

  @IsOptional()
  @IsString()
  @MaxLength(60)
  lastExitAt?: string;

  @IsOptional()
  @Type(() => Number)
  @IsInt()
  @Min(0)
  lastExitRssMb?: number;

  @IsOptional()
  @IsBoolean()
  videosEnabled?: boolean;

  @IsOptional()
  @IsString()
  @MaxLength(300)
  currentUrl?: string;

  @IsOptional()
  @IsArray()
  @IsString({ each: true })
  ackIds?: string[];
}
