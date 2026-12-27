require "set"

module Notes
  class Notebook < Base
    attr_reader :name

    def initialize(name)
      @name = name
      @items = []
    end

    def run
      if @items.empty?
        return
      end
      @items.each do |item|
        puts item
      end
    end

    def self.create(name)
      new(name)
    end

    private

    def helper(a, b)
      a + b
    end
  end

  class << self
    def configure
      yield self
    end
  end
end

def top(level)
  level * 2
end
