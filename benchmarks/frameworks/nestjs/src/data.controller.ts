import { Body, Controller, Get, Post, Put, Query } from '@nestjs/common';
import { InjectRepository } from '@nestjs/typeorm';
import { IsInt, IsNumber, IsPositive } from 'class-validator';
import { Repository } from 'typeorm';
import { PurchaseOrder } from './purchase-order.entity';

class NewOrder {
  @IsInt()
  @IsPositive()
  customerId: number;

  @IsNumber()
  @IsPositive()
  total: number;
}

const randomId = () => String(1 + Math.floor(Math.random() * 100000));

/** The data suite's routes (ADR 0088), through TypeORM's repository as Nest's docs show. */
@Controller('data')
export class DataController {
  constructor(@InjectRepository(PurchaseOrder) private readonly orders: Repository<PurchaseOrder>) {}

  @Get('order')
  find(): Promise<PurchaseOrder | null> {
    return this.orders.findOneBy({ id: randomId() });
  }

  @Get('orders')
  newest(@Query('status') status: string): Promise<PurchaseOrder[]> {
    return this.orders.find({ where: { status }, order: { createdAt: 'DESC', id: 'DESC' }, take: 50 });
  }

  @Post('orders')
  create(@Body() order: NewOrder): Promise<PurchaseOrder> {
    return this.orders.save(this.orders.create({ customerId: order.customerId, status: 'NEW', total: order.total.toFixed(2) }));
  }

  /**
   * Reads an order and writes it back with a new total, as TypeORM's docs show. save() increments
   * the version but doesn't check it: TypeORM has no write-time version check.
   */
  @Put('order')
  async update(): Promise<PurchaseOrder> {
    const order = await this.orders.findOneByOrFail({ id: randomId() });
    order.total = (Math.floor(Math.random() * 100000) / 100).toFixed(2);
    return this.orders.save(order);
  }
}
