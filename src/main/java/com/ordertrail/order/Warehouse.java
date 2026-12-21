package com.ordertrail.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "warehouses")
public class Warehouse {
    @Id
    @Column(name = "warehouse_id")
    private String warehouseId;

    @Column(nullable = false)
    private String city;

    protected Warehouse() {
    }

    public Warehouse(String warehouseId, String city) {
        this.warehouseId = warehouseId;
        this.city = city;
    }

    public String getWarehouseId() {
        return warehouseId;
    }

    public String getCity() {
        return city;
    }
}
