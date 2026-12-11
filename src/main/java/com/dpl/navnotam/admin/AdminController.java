package com.dpl.navnotam.admin;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The database view. Only GET mappings exist here, and AdminAccessFilter guards the whole path. */
@RestController
@RequestMapping("/api/admin/database")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final DatabaseViewService database;

    public AdminController(DatabaseViewService database) {
        this.database = database;
    }

    @GetMapping
    public Map<String, Object> overview() {
        return database.overview();
    }

    @GetMapping("/tables/{table}")
    public Map<String, Object> structure(@PathVariable String table) {
        return database.structure(table);
    }

    @GetMapping("/tables/{table}/rows")
    public Map<String, Object> rows(@PathVariable String table,
                                    @RequestParam(defaultValue = "0") int offset,
                                    @RequestParam(defaultValue = "50") int limit,
                                    @RequestParam(required = false) String sort,
                                    @RequestParam(defaultValue = "false") boolean descending,
                                    @RequestParam(required = false) String column,
                                    @RequestParam(required = false) String q) {
        return database.rows(table, offset, limit, sort, descending, column, q);
    }
}
