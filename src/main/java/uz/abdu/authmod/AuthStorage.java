package uz.abdu.authmod;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent JSON storage for registered player accounts and temporary brute-force lockouts.
 */
public class AuthStorage {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Path DATA_PATH = FMLPaths.CONFIGDIR.get().resolve("authmod").resolve("accounts.json");
    private static final Type MAP_TYPE = new TypeToken<Map<String, AccountRecord>>() {}.getType();

    public static class AccountRecord {
        public String username;
        public String salt;
        public String hash;
        public long registeredAt;
        public long lastLoginAt;
        public String lastIp;

        public AccountRecord() {
        }

        public AccountRecord(String username, String salt, String hash, long registeredAt, String lastIp) {
            this.username = username;
            this.salt = salt;
            this.hash = hash;
            this.registeredAt = registeredAt;
            this.lastLoginAt = registeredAt;
            this.lastIp = lastIp;
        }
    }

    private final Map<String, AccountRecord> accounts = new ConcurrentHashMap<>();
    private final Map<String, Long> lockoutsUntil = new ConcurrentHashMap<>();
    private final Map<String, Integer> failedAttempts = new ConcurrentHashMap<>();

    public synchronized void load() {
        accounts.clear();
        if (!Files.exists(DATA_PATH)) {
            save();
            return;
        }
        try (Reader reader = Files.newBufferedReader(DATA_PATH)) {
            Map<String, AccountRecord> loaded = GSON.fromJson(reader, MAP_TYPE);
            if (loaded != null) {
                for (Map.Entry<String, AccountRecord> e : loaded.entrySet()) {
                    accounts.put(normalize(e.getKey()), e.getValue());
                }
            }
        } catch (Exception e) {
            System.err.println("[AuthMod] Failed to load accounts.json: " + e.getMessage());
        }
    }

    public synchronized void save() {
        try {
            Files.createDirectories(DATA_PATH.getParent());
            try (Writer writer = Files.newBufferedWriter(DATA_PATH)) {
                GSON.toJson(accounts, MAP_TYPE, writer);
            }
        } catch (IOException e) {
            System.err.println("[AuthMod] Failed to save accounts.json: " + e.getMessage());
        }
    }

    public static String normalize(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    public boolean isRegistered(String username) {
        return accounts.containsKey(normalize(username));
    }

    public AccountRecord getAccount(String username) {
        return accounts.get(normalize(username));
    }

    public void register(String username, String password, String ip) {
        String key = normalize(username);
        String salt = PasswordHasher.generateSaltBase64();
        String hash = PasswordHasher.hashPassword(password, salt);
        accounts.put(key, new AccountRecord(username, salt, hash, System.currentTimeMillis(), ip));
        failedAttempts.remove(key);
        lockoutsUntil.remove(key);
        save();
    }

    public boolean verifyPassword(String username, String password) {
        AccountRecord rec = accounts.get(normalize(username));
        if (rec == null) {
            return false;
        }
        return PasswordHasher.verify(password, rec.salt, rec.hash);
    }

    public void updateLoginMeta(String username, String ip) {
        String key = normalize(username);
        AccountRecord rec = accounts.get(key);
        if (rec != null) {
            rec.lastLoginAt = System.currentTimeMillis();
            rec.lastIp = ip;
            failedAttempts.remove(key);
            lockoutsUntil.remove(key);
            save();
        }
    }

    public void setPassword(String username, String newPassword) {
        String key = normalize(username);
        AccountRecord rec = accounts.get(key);
        if (rec != null) {
            String salt = PasswordHasher.generateSaltBase64();
            rec.salt = salt;
            rec.hash = PasswordHasher.hashPassword(newPassword, salt);
            save();
        }
    }

    public boolean unregister(String username) {
        String key = normalize(username);
        boolean removed = accounts.remove(key) != null;
        if (removed) {
            failedAttempts.remove(key);
            lockoutsUntil.remove(key);
            save();
        }
        return removed;
    }

    public int recordFailedAttempt(String username, int maxAttempts, long lockoutMillis) {
        String key = normalize(username);
        int count = failedAttempts.merge(key, 1, Integer::sum);
        if (count >= maxAttempts) {
            lockoutsUntil.put(key, System.currentTimeMillis() + lockoutMillis);
            failedAttempts.remove(key);
        }
        return count;
    }

    public long getLockoutRemainingMillis(String username) {
        String key = normalize(username);
        Long until = lockoutsUntil.get(key);
        if (until == null) {
            return 0L;
        }
        long remaining = until - System.currentTimeMillis();
        if (remaining <= 0L) {
            lockoutsUntil.remove(key);
            return 0L;
        }
        return remaining;
    }
}
