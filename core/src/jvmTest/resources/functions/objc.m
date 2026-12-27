#import <Foundation/Foundation.h>

@interface Notebook : NSObject
@property (nonatomic) NSString *name;
- (void)run;
@end

@implementation Notebook

- (instancetype)initWithName:(NSString *)name
{
    self = [super init];
    if (self) {
        _name = name;
    }
    return self;
}

- (void)run {
    for (id item in self.items) {
        NSLog(@"%@", item);
    }
}

+ (instancetype)create
{
    return [[self alloc] init];
}

@end

static int helper(int a)
{
    return a;
}
