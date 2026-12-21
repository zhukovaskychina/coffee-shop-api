package shop.coffee;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MenuController {
    private final Catalog catalog;

    MenuController(Catalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping(value = "/api/v1/menu", produces = "application/json")
    Model.Menu menu() {
        return catalog.menu();
    }
}
