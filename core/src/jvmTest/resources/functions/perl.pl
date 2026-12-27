use strict;
use warnings;

package Notes::Notebook;

sub new {
    my ($class, $name) = @_;
    my $self = { name => $name };
    return bless $self, $class;
}

sub run {
    my $self = shift;
    if ($self->{name}) {
        print "x";
    }
    foreach my $item (@items) {
        print $item;
    }
}

BEGIN {
    print "begin";
}

=head1 NAME

Notes - a notebook

=cut

sub helper { return 1; }

1;
