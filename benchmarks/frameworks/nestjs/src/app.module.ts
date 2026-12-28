import { HttpModule, HttpService } from '@nestjs/axios';
import { Module } from '@nestjs/common';
import { TypeOrmModule } from '@nestjs/typeorm';
import { BenchController } from './bench.controller';
import { ClientController } from './client.controller';
import { Customer } from './customer.entity';
import { DataController } from './data.controller';
import { PurchaseOrder } from './purchase-order.entity';
import { QueryController } from './query.controller';
import { AxiosUpstream, HttpServiceUpstream, UndiciUpstream, Upstream, upstreamUrl } from './upstream';
import { World } from './world.entity';

@Module({
  imports: [
    TypeOrmModule.forRoot({
      type: 'postgres',
      host: process.env.DB_HOST ?? '127.0.0.1',
      port: Number(process.env.DB_PORT ?? 5432),
      username: 'bench',
      password: 'bench',
      database: 'bench',
      entities: [World, PurchaseOrder, Customer],
      synchronize: false,
      extra: { max: Number(process.env.DB_POOL ?? 16) },
    }),
    TypeOrmModule.forFeature([World, PurchaseOrder]),
    HttpModule.register({ baseURL: upstreamUrl }),
  ],
  controllers: [BenchController, DataController, QueryController, ClientController],
  providers: [
    {
      // The clients suite's client: VARIANT picks one (ADR 0088).
      provide: Upstream,
      inject: [HttpService],
      useFactory: (http: HttpService): Upstream => {
        switch (process.env.VARIANT) {
          case 'axios': return new AxiosUpstream();
          case 'undici': return new UndiciUpstream();
          default: return new HttpServiceUpstream(http);
        }
      },
    },
  ],
})
export class AppModule {}
