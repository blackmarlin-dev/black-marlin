package bench;

import org.springframework.data.jpa.repository.JpaRepository;

public interface Worlds extends JpaRepository<World, Integer> {
}
