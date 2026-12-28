import { Controller, Get } from '@nestjs/common';
import { Message, Order, Upstream } from './upstream';

const ORDER = { customer: 'acme', lines: [{ sku: 'A-1', quantity: 2 }, { sku: 'B-7', quantity: 1 }] };

/** The clients suite's routes (ADR 0088): each answers with what the upstream answered. */
@Controller('client')
export class ClientController {
  constructor(private readonly upstream: Upstream) {}

  @Get('json')
  json(): Promise<Message> {
    return this.upstream.json();
  }

  @Get('order')
  order(): Promise<Order> {
    return this.upstream.order(ORDER);
  }
}
