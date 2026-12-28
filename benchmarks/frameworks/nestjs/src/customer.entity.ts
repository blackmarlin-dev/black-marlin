import { Column, Entity, PrimaryColumn } from 'typeorm';

/** A customer of the queries suite (ADR 0088). */
@Entity('customers')
export class Customer {
  @PrimaryColumn()
  id: number;

  @Column()
  name: string;

  @Column()
  country: string;
}
