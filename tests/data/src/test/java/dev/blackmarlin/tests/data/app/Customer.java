package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Encrypt;
import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Json;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/** A customer whose tax id, scan and bank account are encrypted; the tax id can be searched. */
@Table("customers")
public record Customer(@Id UUID id, String name, @Encrypt(searchable = true) String taxId, @Encrypt byte[] scan,
                       @Encrypt @Json Bank bank) {

    public record Bank(String iban, String bic) {
    }

    public static Customer of(String name, String taxId) {
        return new Customer(null, name, taxId, null, null);
    }
}
