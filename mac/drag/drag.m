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
 * Dragging files out of OpenGarden's window into Finder (or onto the desktop, or into any app that
 * takes files) when they are on another device: file promises. macOS shows the files being
 * dragged; where they are dropped, it says which folder, and waits while the app fetches each
 * there, then shows it. A library the app (Java) loads into itself, since a drag must start in
 * the process whose window the pointer is in (mac/src/.../MacDragOut.kt):
 *
 *   og_drag_set_fetcher(fn)              who fetches: fn(token, index, folder) once one is dropped
 *   og_drag_begin(token, count, names)   starts dragging these names from where the pointer is
 *   og_drag_done(token, index, ok)       that one is there now (or couldn't be): macOS is told
 *   og_drag_test(token, count, names, folder)
 *                                        tests only: as if they had been dropped in that folder
 */

#import <AppKit/AppKit.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

typedef void (*OGFetch)(int token, int index, const char *folder);

static OGFetch fetcher;
/** What macOS waits to hear, by "token:index". */
static NSMutableDictionary<NSString *, void (^)(NSError *)> *waiting;
/** Each drag's promises, kept until every one dropped has been kept. */
static NSMutableDictionary<NSNumber *, id> *drags;
/** Where macOS asks for the files: not the main thread, which must keep drawing. */
static NSOperationQueue *queue;

void og_drag_done(int token, int index, int ok);

static void prepare(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        waiting = [NSMutableDictionary dictionary];
        drags = [NSMutableDictionary dictionary];
        queue = [NSOperationQueue new];
        queue.name = @"OpenGarden drag";
        queue.maxConcurrentOperationCount = 4;
    });
}

@interface OGPromises : NSObject <NSFilePromiseProviderDelegate, NSDraggingSource>
@property(nonatomic) int token;
@property(nonatomic, copy) NSArray<NSString *> *names;
@property(nonatomic) NSInteger asked;
@property(nonatomic) NSInteger kept;
@property(nonatomic) BOOL ended;
@end

@implementation OGPromises

- (NSString *)filePromiseProvider:(NSFilePromiseProvider *)provider fileNameForType:(NSString *)fileType {
    return self.names[[provider.userInfo integerValue]];
}

- (void)filePromiseProvider:(NSFilePromiseProvider *)provider writePromiseToURL:(NSURL *)url completionHandler:(void (^)(NSError *))completion {
    int index = (int)[provider.userInfo integerValue];
    @synchronized (waiting) {
        waiting[[NSString stringWithFormat:@"%d:%d", self.token, index]] = [completion copy];
        self.asked++;
    }
    // The folder it was dropped in: the app fetches it there its own way (as "name 2" if the name is taken).
    NSString *folder = url.URLByDeletingLastPathComponent.path;
    if (fetcher) fetcher(self.token, index, folder.fileSystemRepresentation);
    else og_drag_done(self.token, index, 0);
}

- (NSOperationQueue *)operationQueueForFilePromiseProvider:(NSFilePromiseProvider *)provider {
    return queue;
}

- (NSDragOperation)draggingSession:(NSDraggingSession *)session sourceOperationMaskForDraggingContext:(NSDraggingContext)context {
    // Out of the app only: inside its own window a drop means nothing.
    return context == NSDraggingContextOutsideApplication ? NSDragOperationCopy : NSDragOperationNone;
}

- (void)draggingSession:(NSDraggingSession *)session endedAtPoint:(NSPoint)point operation:(NSDragOperation)operation {
    @synchronized (waiting) {
        self.ended = YES;
        if (self.kept >= self.asked && operation == NSDragOperationNone) [drags removeObjectForKey:@(self.token)];
    }
}

@end

void og_drag_set_fetcher(OGFetch fn) {
    prepare();
    fetcher = fn;
}

static NSArray<NSString *> *strings(int count, const char **names) {
    NSMutableArray *list = [NSMutableArray arrayWithCapacity:count];
    for (int i = 0; i < count; i++) [list addObject:[NSString stringWithUTF8String:names[i]] ?: @"File"];
    return list;
}

static UTType *typeOf(NSString *name) {
    return (name.pathExtension.length ? [UTType typeWithFilenameExtension:name.pathExtension] : nil) ?: UTTypeData;
}

/** The window the pointer is over, if it is the app's; else the app's key window. */
static NSWindow *windowUnderPointer(void) {
    NSInteger number = [NSWindow windowNumberAtPoint:NSEvent.mouseLocation belowWindowWithWindowNumber:0];
    NSWindow *window = [NSApp windowWithWindowNumber:number];
    return window ?: NSApp.keyWindow ?: NSApp.mainWindow;
}

int og_drag_begin(int token, int count, const char **names) {
    prepare();
    if (count <= 0) return 0;
    NSArray<NSString *> *list = strings(count, names);
    // AppKit's own thread starts drags. Not waited for: the app's thread may be what it waits on.
    dispatch_async(dispatch_get_main_queue(), ^{
        NSWindow *window = windowUnderPointer();
        NSView *view = window.contentView;
        if (!view) return;
        OGPromises *promises = [OGPromises new];
        promises.token = token;
        promises.names = list;
        NSPoint at = [view convertPoint:window.mouseLocationOutsideOfEventStream fromView:nil];
        NSMutableArray<NSDraggingItem *> *items = [NSMutableArray arrayWithCapacity:list.count];
        [list enumerateObjectsUsingBlock:^(NSString *name, NSUInteger i, BOOL *stop) {
            UTType *type = typeOf(name);
            NSFilePromiseProvider *provider = [[NSFilePromiseProvider alloc] initWithFileType:type.identifier delegate:promises];
            provider.userInfo = @(i);
            NSDraggingItem *item = [[NSDraggingItem alloc] initWithPasteboardWriter:provider];
            NSImage *icon = [NSWorkspace.sharedWorkspace iconForContentType:type];
            icon.size = NSMakeSize(64, 64);
            CGFloat step = MIN(i, 4) * 6;
            [item setDraggingFrame:NSMakeRect(at.x - 32 + step, at.y - 32 - step, 64, 64) contents:icon];
            [items addObject:item];
        }];
        // The press that began it, as AppKit wants one; made anew if AppKit's last event was another.
        NSEvent *event = NSApp.currentEvent;
        if (!event || event.window != window || (event.type != NSEventTypeLeftMouseDown && event.type != NSEventTypeLeftMouseDragged)) {
            event = [NSEvent mouseEventWithType:NSEventTypeLeftMouseDragged location:window.mouseLocationOutsideOfEventStream modifierFlags:0
                                      timestamp:NSProcessInfo.processInfo.systemUptime windowNumber:window.windowNumber context:nil eventNumber:0 clickCount:1 pressure:1];
        }
        @synchronized (waiting) { drags[@(token)] = promises; }
        NSDraggingSession *session = [view beginDraggingSessionWithItems:items event:event source:promises];
        session.animatesToStartingPositionsOnCancelOrFail = YES;
        session.draggingFormation = NSDraggingFormationPile;
    });
    return 1;
}

void og_drag_done(int token, int index, int ok) {
    prepare();
    void (^completion)(NSError *) = nil;
    @synchronized (waiting) {
        NSString *key = [NSString stringWithFormat:@"%d:%d", token, index];
        completion = waiting[key];
        [waiting removeObjectForKey:key];
        OGPromises *promises = drags[@(token)];
        if (promises) {
            promises.kept++;
            if (promises.ended && promises.kept >= promises.asked) [drags removeObjectForKey:@(token)];
        }
    }
    if (completion) completion(ok ? nil : [NSError errorWithDomain:NSCocoaErrorDomain code:NSFileWriteUnknownError userInfo:nil]);
}

/** Tests only: as if [names] had been dragged out and dropped in [folder]. Prints "kept <i>" or "failed <i>" as macOS would hear. */
void og_drag_test(int token, int count, const char **names, const char *folder) {
    prepare();
    OGPromises *promises = [OGPromises new];
    promises.token = token;
    promises.names = strings(count, names);
    @synchronized (waiting) { drags[@(token)] = promises; }
    NSString *into = [NSString stringWithUTF8String:folder];
    for (int i = 0; i < count; i++) {
        NSFilePromiseProvider *provider = [[NSFilePromiseProvider alloc] initWithFileType:typeOf(promises.names[i]).identifier delegate:promises];
        provider.userInfo = @(i);
        NSURL *url = [NSURL fileURLWithPath:[into stringByAppendingPathComponent:[promises filePromiseProvider:provider fileNameForType:@""]]];
        [queue addOperationWithBlock:^{
            [promises filePromiseProvider:provider writePromiseToURL:url completionHandler:^(NSError *error) {
                fprintf(stderr, "drag test: %s %d\n", error ? "failed" : "kept", i);
            }];
        }];
    }
}
