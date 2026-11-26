import { Type } from "class-transformer";
import {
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
}
