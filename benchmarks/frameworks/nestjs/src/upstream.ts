import { HttpService } from '@nestjs/axios';
import axios, { AxiosInstance } from 'axios';
import { firstValueFrom } from 'rxjs';
import { request } from 'undici';

export interface Message {
  message: string;
}

export interface Order {
  id: string;
  customer: string;
  items: number;
}

/**
 * The clients suite's calls (ADR 0088), through one Node client: Nest's HttpService, axios on its
 * own, or undici. The VARIANT the suite starts the app with picks one.
 */
export abstract class Upstream {
  abstract json(): Promise<Message>;
  abstract order(order: object): Promise<Order>;
}

export const upstreamUrl = process.env.UPSTREAM ?? 'http://127.0.0.1:18491';

/** HttpService from @nestjs/axios, as Nest's HTTP module docs show. */
export class HttpServiceUpstream extends Upstream {
  constructor(private readonly http: HttpService) {
    super();
  }

  async json(): Promise<Message> {
    return (await firstValueFrom(this.http.get<Message>('/json'))).data;
  }

  async order(order: object): Promise<Order> {
    return (await firstValueFrom(this.http.post<Order>('/orders', order))).data;
  }
}

/** axios on its own, with an instance for the upstream as axios's docs show. */
export class AxiosUpstream extends Upstream {
  private readonly client: AxiosInstance = axios.create({ baseURL: upstreamUrl });

  async json(): Promise<Message> {
    return (await this.client.get<Message>('/json')).data;
  }

  async order(order: object): Promise<Order> {
    return (await this.client.post<Order>('/orders', order)).data;
  }
}

/** undici's request(), on its global keep-alive agent, as undici's docs show. */
export class UndiciUpstream extends Upstream {
  async json(): Promise<Message> {
    const { body } = await request(`${upstreamUrl}/json`);
    return (await body.json()) as Message;
  }

  async order(order: object): Promise<Order> {
    const { body } = await request(`${upstreamUrl}/orders`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(order),
    });
    return (await body.json()) as Order;
  }
}
