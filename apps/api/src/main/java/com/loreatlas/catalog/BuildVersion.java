package com.loreatlas.catalog;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Component;

/** Comes from Maven build-info; missing build metadata is never presented as a release. */
@Component
public final class BuildVersion {
    private final String value;

    public BuildVersion(ObjectProvider<BuildProperties> properties) {
        BuildProperties build=properties.getIfAvailable();
        String version=build==null?null:build.getVersion();
        value=version==null || version.isBlank()?"unknown":version;
    }

    public String value() { return value; }
}
