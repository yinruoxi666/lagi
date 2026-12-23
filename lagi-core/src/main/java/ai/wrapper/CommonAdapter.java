package ai.wrapper;

import ai.common.ModelService;
import ai.common.pojo.Driver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class CommonAdapter implements IWrapper {
    @Override
    public List<Driver> getDrivers(String model) {
        return initDrivers(model, null);
    }

    @Override
    public List<Driver> getDrivers(String model, String alias) {
        return initDrivers(model, alias);
    }

    protected Map<String, String> getModelDriverMap() {
        return null;
    }

    private List<Driver> initDrivers(String modelStr, String alias) {
        Map<String, String> modelMap = splitModels(modelStr, alias);
        List<Driver> drivers = new ArrayList<>();
        for (Map.Entry<String, String> entry : modelMap.entrySet()) {
            String driver = entry.getKey();
            String model = entry.getValue();
            drivers.add(initDriver(model, driver));
        }
        return drivers;
    }

    private Map<String, String> splitModels(String model, String alias) {
        String[] models = model.split(",");
        Map<String, String> driverMap = getModelDriverMap();
        Map<String, String> aliasMap = ModelService.parseAliasMap(alias);
        Map<String, List<String>> groupedItems = new HashMap<>();
        for (String raw : models) {
            String m = raw.trim();
            if (m.isEmpty()) {
                continue;
            }
            String driver = driverMap.get(m);
            if (driver == null) {
                String target = aliasMap.get(m);
                if (target != null) {
                    driver = driverMap.get(target);
                }
            }
            groupedItems.computeIfAbsent(driver, k -> new ArrayList<>()).add(m);
        }
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : groupedItems.entrySet()) {
            result.put(entry.getKey(), String.join(",", entry.getValue()));
        }
        return result;
    }

    private Driver initDriver(String model, String driver) {
        return Driver.builder()
                .model(model)
                .driver(driver)
                .build();
    }
}
