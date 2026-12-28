package bench;

import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;

/** The clients suite's upstream as an HTTP interface, on RestClient. */
public interface UpstreamService {

    @GetExchange("/json")
    BenchController.Message json();

    @PostExchange("/orders")
    BenchController.Order order(@RequestBody BenchController.CreateOrder order);
}
