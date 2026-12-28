import { Controller, Get, Query } from '@nestjs/common';
import { InjectRepository } from '@nestjs/typeorm';
import { Repository } from 'typeorm';
import { PurchaseOrder } from './purchase-order.entity';

/** The queries suite's routes (ADR 0088), through TypeORM's QueryBuilder as its docs show. */
@Controller('query')
export class QueryController {
  constructor(@InjectRepository(PurchaseOrder) private readonly orders: Repository<PurchaseOrder>) {}

  /** The 50 newest paid orders of customers in the country, with the customer's name. */
  @Get('orders')
  paidOrders(@Query('country') country: string) {
    return this.orders.createQueryBuilder('order')
      .innerJoin('order.customer', 'customer')
      .select('order.id', 'id')
      .addSelect('order.total', 'total')
      .addSelect('customer.name', 'customer')
      .addSelect('order.createdAt', 'createdAt')
      .where('order.status = :status', { status: 'PAID' })
      .andWhere('customer.country = :country', { country })
      .orderBy('order.createdAt', 'DESC')
      .limit(50)
      .getRawMany();
  }

  /** The 20 customers in the country who paid the most, with their order count and sum. */
  @Get('report')
  report(@Query('country') country: string) {
    return this.orders.createQueryBuilder('order')
      .innerJoin('order.customer', 'customer')
      .select('order.customerId', 'customerId')
      .addSelect('customer.name', 'customer')
      .addSelect('COUNT(order.id)', 'orders')
      .addSelect('SUM(order.total)', 'total')
      .where('order.status = :status', { status: 'PAID' })
      .andWhere('customer.country = :country', { country })
      .groupBy('order.customerId')
      .addGroupBy('customer.name')
      .orderBy('total', 'DESC')
      .addOrderBy('order.customerId', 'ASC')
      .limit(20)
      .getRawMany();
  }
}
