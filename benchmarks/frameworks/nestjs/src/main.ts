import 'reflect-metadata';
import { ValidationPipe } from '@nestjs/common';
import { NestFactory } from '@nestjs/core';
import { FastifyAdapter } from '@nestjs/platform-fastify';
import cluster from 'node:cluster';
import { AppModule } from './app.module';

// WORKERS processes share the port through node:cluster, so Node can use as many cores as the
// JVM apps; ADAPTER picks Express (Nest's default) or Fastify.
const workers = Number(process.env.WORKERS ?? 1);
const port = Number(process.env.PORT ?? 18490);

async function bootstrap() {
  const logger: ('error' | 'warn')[] = ['error', 'warn'];
  const app = process.env.ADAPTER === 'fastify'
    ? await NestFactory.create(AppModule, new FastifyAdapter(), { logger })
    : await NestFactory.create(AppModule, { logger });
  app.useGlobalPipes(new ValidationPipe({ transform: true }));
  app.enableShutdownHooks();
  await app.listen(port, '127.0.0.1');
}

if (workers > 1 && cluster.isPrimary) {
  for (let i = 0; i < workers; i++) cluster.fork();
  const stop = () => {
    for (const worker of Object.values(cluster.workers ?? {})) worker?.kill('SIGTERM');
    process.exit(0);
  };
  process.on('SIGTERM', stop);
  process.on('SIGINT', stop);
} else {
  void bootstrap();
}
