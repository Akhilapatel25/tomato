package com.tomato.eval;

import com.tomato.auth.JwtService;
import com.tomato.eval.EvalDtos.EvalActorsRequest;
import com.tomato.eval.EvalDtos.EvalActorsResponse;
import com.tomato.eval.EvalDtos.RiderActor;
import com.tomato.eval.EvalDtos.SimpleActor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EvalService {

    private final JdbcTemplate jdbcTemplate;
    private final JwtService jwtService;

    public EvalService(JdbcTemplate jdbcTemplate, JwtService jwtService) {
        this.jdbcTemplate = jdbcTemplate;
        this.jwtService = jwtService;
    }

    @Transactional
    public EvalActorsResponse seedActors(EvalActorsRequest req) {
        int riderCount = req.riders() != null ? req.riders() : 0;
        int restaurantCount = req.restaurants() != null ? req.restaurants() : 0;
        int customerCount = req.customers() != null ? req.customers() : 0;
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;

        List<RiderActor> riders = new ArrayList<>(riderCount);
        for (int i = 0; i < riderCount; i++) {
            String id = "rider_" + UUID.randomUUID().toString().substring(0, 12);
            jdbcTemplate.update("INSERT INTO actors (id, role, name) VALUES (?, 'rider', ?)", id, "Rider " + id);
            jdbcTemplate.update("INSERT INTO riders (id, capacity, active_orders_count, status) VALUES (?, ?, 0, 'OFFLINE')",
                    id, capacity);
            riders.add(new RiderActor(id, jwtService.generateToken(id, "rider"), capacity));
        }

        List<SimpleActor> restaurants = new ArrayList<>(restaurantCount);
        for (int i = 0; i < restaurantCount; i++) {
            String id = "rest_" + UUID.randomUUID().toString().substring(0, 12);
            double lat = req.near().lat() + jitter();
            double lng = req.near().lng() + jitter();
            jdbcTemplate.update("INSERT INTO actors (id, role, name) VALUES (?, 'restaurant', ?)", id, "Restaurant " + id);
            jdbcTemplate.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)",
                    id, "Restaurant " + id, lat, lng);
            restaurants.add(new SimpleActor(id, jwtService.generateToken(id, "restaurant")));
        }

        List<SimpleActor> customers = new ArrayList<>(customerCount);
        for (int i = 0; i < customerCount; i++) {
            String id = "cust_" + UUID.randomUUID().toString().substring(0, 12);
            jdbcTemplate.update("INSERT INTO actors (id, role, name) VALUES (?, 'customer', ?)", id, "Customer " + id);
            customers.add(new SimpleActor(id, jwtService.generateToken(id, "customer")));
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private double jitter() {
        return ThreadLocalRandom.current().nextDouble(-0.01, 0.01);
    }
}
