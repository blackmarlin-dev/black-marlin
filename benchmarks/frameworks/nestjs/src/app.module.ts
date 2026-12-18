import { Module } from '@nestjs/common';
import { TypeOrmModule } from '@nestjs/typeorm';
import { BenchController } from './bench.controller';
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
      entities: [World],
      synchronize: false,
      extra: { max: Number(process.env.DB_POOL ?? 16) },
    }),
    TypeOrmModule.forFeature([World]),
  ],
  controllers: [BenchController],
})
export class AppModule {}
