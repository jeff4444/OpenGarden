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
 * `OpenGarden --camera-extension activate | deactivate | status`: asks macOS to turn OpenGarden
 * Camera (the camera extension inside the app) on or off, or says where it stands. Only the
 * app's own program may ask, so the app runs this program again with these words. It prints
 * one word per line as things happen, and ends with the last:
 *
 *   needs-approval   the person has to allow it in System Settings (it keeps waiting)
 *   on, off          done
 *   after-restart    done, once the Mac restarts
 *   status: on | waiting | off
 *   failed <code> <words>
 */

#import <Foundation/Foundation.h>
#import <SystemExtensions/SystemExtensions.h>

static NSString *const Identifier = @"dev.opengarden.mac.camera";

static void say(NSString *line) {
    printf("%s\n", line.UTF8String);
    fflush(stdout);
}

@interface OGCameraRequest : NSObject <OSSystemExtensionRequestDelegate>
@property(nonatomic) BOOL turningOn;
@end

@implementation OGCameraRequest

- (OSSystemExtensionReplacementAction)request:(OSSystemExtensionRequest *)request
                  actionForReplacingExtension:(OSSystemExtensionProperties *)existing
                                withExtension:(OSSystemExtensionProperties *)extension {
    // A newer OpenGarden brings a newer camera: it takes the old one's place.
    return OSSystemExtensionReplacementActionReplace;
}

- (void)requestNeedsUserApproval:(OSSystemExtensionRequest *)request {
    say(@"needs-approval");
}

- (void)request:(OSSystemExtensionRequest *)request didFinishWithResult:(OSSystemExtensionRequestResult)result {
    say(result == OSSystemExtensionRequestWillCompleteAfterReboot ? @"after-restart" : (self.turningOn ? @"on" : @"off"));
    exit(0);
}

- (void)request:(OSSystemExtensionRequest *)request didFailWithError:(NSError *)error {
    say([NSString stringWithFormat:@"failed %ld %@", (long)error.code, error.localizedDescription]);
    exit(1);
}

- (void)request:(OSSystemExtensionRequest *)request foundProperties:(NSArray<OSSystemExtensionProperties *> *)properties {
    NSString *state = @"off";
    for (OSSystemExtensionProperties *found in properties) {
        if (found.isEnabled) state = @"on";
        else if (found.isAwaitingUserApproval && ![state isEqualToString:@"on"]) state = @"waiting";
    }
    say([@"status: " stringByAppendingString:state]);
    exit(0);
}

@end

int og_camera_extension(const char *what) {
    @autoreleasepool {
        dispatch_queue_t main = dispatch_get_main_queue();
        OSSystemExtensionRequest *request;
        OGCameraRequest *handler = [OGCameraRequest new];
        if (strcmp(what, "activate") == 0) {
            handler.turningOn = YES;
            request = [OSSystemExtensionRequest activationRequestForExtension:Identifier queue:main];
        } else if (strcmp(what, "deactivate") == 0) {
            request = [OSSystemExtensionRequest deactivationRequestForExtension:Identifier queue:main];
        } else if (strcmp(what, "status") == 0) {
            request = [OSSystemExtensionRequest propertiesRequestForExtension:Identifier queue:main];
        } else {
            say(@"failed 0 activate, deactivate or status");
            return 1;
        }
        request.delegate = handler;
        [[OSSystemExtensionManager sharedManager] submitRequest:request];
        // The person may take a while to allow it; after ten minutes this stops waiting, and
        // the request still stands in System Settings.
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 600 * NSEC_PER_SEC), main, ^{
            say(@"still-waiting");
            exit(2);
        });
        dispatch_main();
    }
}
