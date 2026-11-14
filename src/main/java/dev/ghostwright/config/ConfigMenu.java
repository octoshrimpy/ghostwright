package dev.ghostwright.config;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/** ModMenu entrypoint, kept apart from {@link Config} so that class still loads when ModMenu isn't installed. */
public final class ConfigMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return Config::screen;
    }
}
