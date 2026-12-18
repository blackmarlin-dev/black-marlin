import { Body, Controller, Get, Header, Post, Query } from '@nestjs/common';
import { InjectRepository } from '@nestjs/typeorm';
import { Type } from 'class-transformer';
import { ArrayMaxSize, ArrayMinSize, IsArray, IsInt, IsNotEmpty, IsPositive, IsString, MaxLength, ValidateNested } from 'class-validator';
import { randomUUID } from 'node:crypto';
import { Repository } from 'typeorm';
import { World } from './world.entity';

class OrderLine {
  @IsString()
  @IsNotEmpty()
  sku: string;

  @IsInt()
  @IsPositive()
  quantity: number;
}

class CreateOrder {
  @IsString()
  @IsNotEmpty()
  @MaxLength(64)
  customer: string;

  @IsArray()
  @ArrayMinSize(1)
  @ArrayMaxSize(50)
  @ValidateNested({ each: true })
  @Type(() => OrderLine)
  lines: OrderLine[];
}

const randomId = () => 1 + Math.floor(Math.random() * 10000);

/** The five routes every app in benchmarks/frameworks serves, written the way Nest's docs show. */
@Controller()
export class BenchController {
  constructor(@InjectRepository(World) private readonly worlds: Repository<World>) {}

  @Get('plaintext')
  @Header('Content-Type', 'text/plain')
  plaintext(): string {
    return 'Hello, World!';
  }

  @Get('json')
  json() {
    return { message: 'Hello, World!' };
  }

  @Post('orders')
  create(@Body() order: CreateOrder) {
    return { id: randomUUID(), customer: order.customer, items: order.lines.length };
  }

  @Get('db')
  db(): Promise<World | null> {
    return this.worlds.findOneBy({ id: randomId() });
  }

  @Get('queries')
  async queries(@Query('count') count?: string): Promise<(World | null)[]> {
    const n = Math.min(500, Math.max(1, Number.parseInt(count ?? '1', 10) || 1));
    const result: (World | null)[] = [];
    for (let i = 0; i < n; i++) {
      result.push(await this.worlds.findOneBy({ id: randomId() }));
    }
    return result;
  }
}
