/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

/*
 * OpenGarden.app's own program (Contents/MacOS/OpenGarden): starts the Java runtime the app
 * carries inside this process, as Java's own packager does, so macOS sees OpenGarden running and
 * not a program called "java" (which is what the Dock showed when a script started runtime/bin/java).
 *
 * The runtime's launch library does the work. On a Mac it runs the program a second time on a new
 * thread and keeps the first for the system's event loop: that second call to main() gets the
 * arguments made here, so it goes straight back to the library with them.
 */

#include <Security/Security.h>
#include <dlfcn.h>
#include <limits.h>
#include <mach-o/dyld.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int (*Launch)(int argc, char **argv,
                      int jargc, const char **jargv,
                      int appclassc, const char **appclassv,
                      const char *fullversion, const char *dotversion,
                      const char *pname, const char *lname,
                      unsigned char javaargs, unsigned char cpwildcard,
                      unsigned char javaw, int ergo);

/** In extension.m: `OpenGarden --camera-extension activate | deactivate | status`. */
int og_camera_extension(const char *what);

static Launch launch;
static int count;
static char **made;

static char *joined(const char *a, const char *b) {
    size_t length = strlen(a) + strlen(b) + 1;
    char *out = malloc(length);
    if (out == NULL) exit(1);
    snprintf(out, length, "%s%s", a, b);
    return out;
}

/**
 * True when this program is signed with a Developer ID, as every build people install is. Such a
 * build takes no runtime options from the environment: macOS treats whatever the runtime then runs
 * as OpenGarden, with everything the person allowed OpenGarden (Full Disk Access, Photos,
 * Contacts, Screen Recording...), so a program that could set them could borrow all of that. When
 * it can't tell, it says yes. Only a build for this Mac alone (signed ad hoc) takes them.
 */
static int signedWithTeam(void) {
    SecCodeRef self = NULL;
    if (SecCodeCopySelf(kSecCSDefaultFlags, &self) != errSecSuccess || self == NULL) return 1;
    CFDictionaryRef info = NULL;
    OSStatus status = SecCodeCopySigningInformation((SecStaticCodeRef) self, kSecCSSigningInformation, &info);
    CFRelease(self);
    if (status != errSecSuccess || info == NULL) return 1;
    int team = CFDictionaryGetValue(info, kSecCodeInfoTeamIdentifier) != NULL;
    CFRelease(info);
    return team;
}

static int go(void) {
    return launch(count, made, 0, NULL, 0, NULL, "", "", "java", "java", 0, 1, 0, 0);
}

int main(int argc, char **argv) {
    // The library's second call, on its own thread.
    if (made != NULL) return go();

    // The app asking macOS about its camera extension: only the app's own program may.
    if (argc == 3 && strcmp(argv[1], "--camera-extension") == 0) return og_camera_extension(argv[2]);

    char path[PATH_MAX];
    uint32_t size = sizeof path;
    char real[PATH_MAX];
    if (_NSGetExecutablePath(path, &size) != 0 || realpath(path, real) == NULL) {
        fprintf(stderr, "OpenGarden: can't tell where the app is\n");
        return 1;
    }
    // .../OpenGarden.app/Contents/MacOS/OpenGarden -> .../OpenGarden.app/Contents
    for (int i = 0; i < 2; i++) {
        char *slash = strrchr(real, '/');
        if (slash == NULL) return 1;
        *slash = '\0';
    }
    const char *contents = real;

    char *library = joined(contents, "/runtime/lib/libjli.dylib");
    void *handle = dlopen(library, RTLD_NOW | RTLD_GLOBAL);
    launch = handle ? (Launch) dlsym(handle, "JLI_Launch") : NULL;
    if (launch == NULL) {
        fprintf(stderr, "OpenGarden: the Java runtime in the app is missing or broken (%s)\n", dlerror());
        return 1;
    }

    // The runtime reads options of its own from these, whatever is passed to it: never in this app.
    unsetenv("JAVA_TOOL_OPTIONS");
    unsetenv("_JAVA_OPTIONS");
    unsetenv("JDK_JAVA_OPTIONS");
    // Extra runtime options for trying things out, split at spaces (as the old launch script did):
    // only in a build for this Mac alone (see signedWithTeam).
    char *extra = signedWithTeam() ? NULL : getenv("OPENGARDEN_JVM_ARGS");
    extra = extra ? strdup(extra) : NULL;
    int extras = 0;
    char *words[64];
    for (char *word = extra ? strtok(extra, " \t") : NULL; word != NULL && extras < 64; word = strtok(NULL, " \t")) words[extras++] = word;

    made = calloc((size_t) (argc + extras + 12), sizeof(char *));
    if (made == NULL) return 1;
    made[count++] = argv[0];
    made[count++] = "-Xdock:name=OpenGarden";
    made[count++] = joined("-Xdock:icon=", joined(contents, "/Resources/OpenGarden.icns"));
    made[count++] = "-Dapple.awt.application.appearance=system";
    made[count++] = "--enable-native-access=ALL-UNNAMED";
    made[count++] = joined("-Dopengarden.native=", joined(contents, "/MacOS/opengarden-native"));
    // Skia's library, signed, where mac/sign.sh put it; with none there skiko takes it from its jar.
    made[count++] = joined("-Dskiko.library.path=", joined(contents, "/app/native"));
    for (int i = 0; i < extras; i++) made[count++] = words[i];
    made[count++] = "-cp";
    made[count++] = joined(contents, "/app/*");
    made[count++] = "dev.opengarden.mac.MainKt";
    for (int i = 1; i < argc; i++) made[count++] = argv[i];
    made[count] = NULL;
    return go();
}
