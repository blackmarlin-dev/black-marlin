package bench;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class World {

    @Id
    private Integer id;

    @Column(name = "random_number")
    private int randomNumber;

    public Integer getId() {
        return id;
    }

    public int getRandomNumber() {
        return randomNumber;
    }
}
